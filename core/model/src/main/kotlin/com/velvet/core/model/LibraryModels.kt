package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
data class StremioQrLinkCode(
    val code: String,
    val link: String,
    val qrCodeUrl: String,
) {
    override fun toString(): String =
        "StremioQrLinkCode(code=${TelemetryRedactor.hashToken(code)})"
}

@Serializable
data class StremioUser(
    val id: String,
    val email: String? = null,
    val traktLinked: Boolean = false,
    val traktExpiresAtEpochSec: Long? = null,
    val lastModifiedIso: String? = null,
) {
    override fun toString(): String =
        "StremioUser(id=${TelemetryRedactor.hashToken(id)}, traktLinked=$traktLinked)"
}

@Serializable
data class LibraryItemState(
    val lastWatchedEpochMs: Long? = null,
    val timeWatchedMs: Long = 0L,
    val timeOffsetMs: Long = 0L,
    val overallTimeWatchedMs: Long = 0L,
    val timesWatched: Int = 0,
    val flaggedWatched: Int = 0,
    val durationMs: Long = 0L,
    val videoId: String? = null,
    val watchedBitfield: String? = null,
    val noNotif: Boolean = false,
)

@Serializable
data class StremioLibraryItem(
    val id: String,
    val name: String,
    val type: String,
    val poster: String? = null,
    val posterShape: String = "poster",
    val removed: Boolean = false,
    val temp: Boolean = false,
    val ctimeEpochMs: Long? = null,
    val mtimeEpochMs: Long,
    val state: LibraryItemState = LibraryItemState(),
    val defaultVideoId: String? = null,
    /**
     * Original wire JSON object retained so unknown top-level and `behaviorHints` fields
     * (`featuredVideoId`, `hasScheduledVideos`, `isLive`, etc.) survive round-trip writes.
     */
    val rawWireJson: String? = null,
) {
    val isInLibrary: Boolean
        get() = !removed && !temp

    val isWatched: Boolean
        get() = state.timesWatched > 0

    val isInContinueWatching: Boolean
        get() = type != "other" && (!removed || temp) && state.timeOffsetMs > 0L

    val progressFraction: Float
        get() = if (state.timeOffsetMs > 0L && state.durationMs > 0L) {
            (state.timeOffsetMs.toDouble() / state.durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }

    val hasWatchProgressOrHistory: Boolean
        get() = state.timesWatched > 0 ||
            state.timeOffsetMs > 0L ||
            state.overallTimeWatchedMs > 0L ||
            !state.watchedBitfield.isNullOrBlank()

    override fun toString(): String =
        "StremioLibraryItem(id=${TelemetryRedactor.hashToken(id)}, type=$type, removed=$removed, temp=$temp, mtime=$mtimeEpochMs)"
}

data class LibraryMergeResult(
    val merged: Map<String, StremioLibraryItem>,
    val toPushRemote: List<StremioLibraryItem>,
    val updatedLocally: List<StremioLibraryItem>,
)

/**
 * Pure Kotlin implementation of Stremio's `_mtime` last-writer-wins library merge
 * with `removed: true` tombstone preservation (matching Stremio/stremio-core `library_bucket.rs`).
 */
object LibrarySyncMerger {
    fun resolveConflict(
        local: StremioLibraryItem,
        remote: StremioLibraryItem,
    ): StremioLibraryItem {
        require(local.id == remote.id) { "Cannot merge library items with different ids" }
        return when {
            remote.mtimeEpochMs > local.mtimeEpochMs -> remote
            local.mtimeEpochMs > remote.mtimeEpochMs -> local
            local.removed && !remote.removed -> local
            else -> remote
        }
    }

    fun merge(
        localItems: Map<String, StremioLibraryItem>,
        remoteItems: Map<String, StremioLibraryItem>,
    ): LibraryMergeResult {
        val allIds = LinkedHashSet<String>(localItems.size + remoteItems.size)
        allIds.addAll(localItems.keys)
        allIds.addAll(remoteItems.keys)

        val merged = LinkedHashMap<String, StremioLibraryItem>(allIds.size)
        val toPushRemote = mutableListOf<StremioLibraryItem>()
        val updatedLocally = mutableListOf<StremioLibraryItem>()

        for (id in allIds) {
            val local = localItems[id]
            val remote = remoteItems[id]
            when {
                local != null && remote == null -> {
                    merged[id] = local
                    toPushRemote.add(local)
                }
                local == null && remote != null -> {
                    merged[id] = remote
                    updatedLocally.add(remote)
                }
                local != null && remote != null -> {
                    val winner = resolveConflict(local, remote)
                    merged[id] = winner
                    if (winner == local && local != remote) {
                        toPushRemote.add(local)
                    } else if (winner == remote && remote != local) {
                        updatedLocally.add(remote)
                    }
                }
            }
        }

        return LibraryMergeResult(
            merged = merged,
            toPushRemote = toPushRemote,
            updatedLocally = updatedLocally,
        )
    }

    fun continueWatching(items: Collection<StremioLibraryItem>): List<StremioLibraryItem> =
        items.asSequence()
            .filter { it.isInContinueWatching }
            .sortedByDescending { it.state.lastWatchedEpochMs ?: it.mtimeEpochMs }
            .toList()

    fun activeLibrary(items: Collection<StremioLibraryItem>): List<StremioLibraryItem> =
        items.asSequence()
            .filter { it.isInLibrary }
            .sortedByDescending { it.mtimeEpochMs }
            .toList()
}

data class ProgressUpdateResult(
    val state: LibraryItemState,
    val lastPlaybackPositionMs: Long,
    val newlyCompleted: Boolean,
)

/**
 * Pure watch-progress and watched-bitfield transitions matching `Stremio/stremio-core`
 * `src/models/player.rs` (`:912-923`, `:1377-1381`) and `src/constants.rs`:
 * - Tracks last playback position separately from persisted `timeOffsetMs`.
 * - Elapsed watch time is 0 on a seek, video switch, or start of a new play session;
 *   contiguous ticks add only `max(0, positionMs - previousPlaybackPositionMs)`.
 * - Resume `timeOffsetMs` only moves forward during contiguous ticks (never reset to 0 mid-playback),
 *   and resets to 0 on playback unload (`applyPlaybackEnded`) ONLY when the user explicitly marked
 *   the playing video watched during this play OR `timeOffsetMs > durationMs * CREDITS_THRESHOLD_COEF` (0.9).
 *   Automatic 70% completion keeps the resume offset on unload below 90%.
 * - Completion triggers once per play when `flaggedWatched == 0` and
 *   `timeWatchedMs > durationMs * WATCHED_THRESHOLD_COEF` (0.7); the guard resets when a new play begins.
 */
object LibraryProgressCalculator {
    const val WATCHED_THRESHOLD_COEF = 0.7
    const val CREDITS_THRESHOLD_COEF = 0.9

    /**
     * Completion fires only when this play crosses the watched threshold from below: watch time at
     * the play's start ([playStartTimeWatchedMs]) at or under the threshold, and above it now. A
     * play that starts past the threshold (for example a resume after an explicit "unwatched"
     * mark) never re-flags the video from its starting position. Null start means no play
     * context (pure calculator use): only the current watch time counts.
     */
    fun crossesWatchedThresholdInThisPlay(playStartTimeWatchedMs: Long?, timeWatchedMs: Long, durationMs: Long): Boolean {
        if (!isPastWatchedThreshold(timeWatchedMs, durationMs)) return false
        return playStartTimeWatchedMs == null || !isPastWatchedThreshold(playStartTimeWatchedMs, durationMs)
    }

    /** Strictly more than 70 % of [durationMs], compared exactly in integer milliseconds. */
    fun isPastWatchedThreshold(timeMs: Long, durationMs: Long): Boolean = timeMs * 10L > durationMs * 7L

    /** Strictly more than 90 % of [durationMs] (credits), compared exactly in integer milliseconds. */
    fun isPastCreditsThreshold(offsetMs: Long, durationMs: Long): Boolean = offsetMs * 10L > durationMs * 9L

    fun applyProgress(
        prevState: LibraryItemState,
        previousPlaybackPositionMs: Long?,
        positionMs: Long,
        durationMs: Long,
        videoId: String,
        nowEpochMs: Long,
        orderedVideoIds: List<String> = emptyList(),
        isSeek: Boolean = false,
        isNewPlaySession: Boolean = false,
        explicitElapsedMs: Long? = null,
        sessionTimeWatchedTargetMs: Long? = null,
        sessionOverallTimeWatchedTargetMs: Long? = null,
        alreadyCompletedInSession: Boolean = false,
        playStartTimeWatchedMs: Long? = null,
    ): ProgressUpdateResult {
        val clampedPos = positionMs.coerceAtLeast(0L)
        val clampedDur = if (durationMs > 0L) durationMs else prevState.durationMs

        val switchedVideo = prevState.videoId != null && prevState.videoId != videoId
        val resetPlay = switchedVideo || isNewPlaySession

        val baseTimeWatched = if (resetPlay) 0L else prevState.timeWatchedMs
        val baseOverallTimeWatched = prevState.overallTimeWatchedMs
        val alreadyFlagged = alreadyCompletedInSession || (!resetPlay && prevState.flaggedWatched != 0)
        var flaggedWatched = if (alreadyFlagged) 1 else 0
        var timesWatched = prevState.timesWatched
        var watchedBitfield = prevState.watchedBitfield

        val timeWatched: Long
        val overallTimeWatched: Long
        if (sessionTimeWatchedTargetMs != null && sessionOverallTimeWatchedTargetMs != null) {
            timeWatched = maxOf(baseTimeWatched, sessionTimeWatchedTargetMs.coerceAtLeast(0L))
            overallTimeWatched = maxOf(baseOverallTimeWatched, sessionOverallTimeWatchedTargetMs.coerceAtLeast(0L))
        } else {
            val elapsedMs = if (explicitElapsedMs != null) {
                explicitElapsedMs.coerceAtLeast(0L)
            } else {
                when {
                    resetPlay -> 0L
                    isSeek -> 0L
                    previousPlaybackPositionMs == null -> 0L
                    else -> (clampedPos - previousPlaybackPositionMs).coerceAtLeast(0L)
                }
            }
            timeWatched = baseTimeWatched + elapsedMs
            overallTimeWatched = baseOverallTimeWatched + elapsedMs
        }

        val nextOffset = when {
            resetPlay -> clampedPos
            isSeek -> clampedPos
            previousPlaybackPositionMs == null -> clampedPos
            else -> maxOf(prevState.timeOffsetMs, clampedPos)
        }

        val newlyCompleted = clampedDur > 0L &&
            !alreadyFlagged &&
            crossesWatchedThresholdInThisPlay(playStartTimeWatchedMs, timeWatched, clampedDur)
        if (newlyCompleted) {
            flaggedWatched = 1
            timesWatched += 1
            if (orderedVideoIds.isNotEmpty() && orderedVideoIds.contains(videoId)) {
                val bf = StremioWatchedBitfield.tryConstructAndResize(watchedBitfield, orderedVideoIds)
                if (bf != null && bf.setVideo(videoId, true)) {
                    watchedBitfield = bf.serialize()
                }
            }
        }

        val nextState = prevState.copy(
            lastWatchedEpochMs = nowEpochMs,
            timeWatchedMs = timeWatched,
            timeOffsetMs = nextOffset,
            overallTimeWatchedMs = overallTimeWatched,
            timesWatched = timesWatched,
            flaggedWatched = flaggedWatched,
            durationMs = clampedDur,
            videoId = videoId,
            watchedBitfield = watchedBitfield,
        )
        return ProgressUpdateResult(
            state = nextState,
            lastPlaybackPositionMs = clampedPos,
            newlyCompleted = newlyCompleted,
        )
    }

    /**
     * Applies Stremio's playback unload rule (`player.rs:912-923`, `:1377-1381`): resets
     * `timeOffsetMs = 0` ONLY when the user explicitly marked the playing video watched during
     * this play OR playback progressed past 90% (`CREDITS_THRESHOLD_COEF`). Automatic 70%
     * completion keeps the resume offset when unloading below 90%.
     *
     * When [videoId] differs from `prevState.videoId`, applies the new [videoId] and resets
     * the prior episode's offset/watch accumulator before applying [positionMs] and
     * [additionalElapsedMs].
     */
    fun applyPlaybackEnded(
        prevState: LibraryItemState,
        positionMs: Long,
        durationMs: Long,
        nowEpochMs: Long,
        explicitlyMarkedWatchedInPlay: Boolean = false,
        videoId: String? = null,
        additionalElapsedMs: Long = 0L,
        orderedVideoIds: List<String> = emptyList(),
        isNewPlaySession: Boolean = false,
        sessionTimeWatchedTargetMs: Long? = null,
        sessionOverallTimeWatchedTargetMs: Long? = null,
        alreadyCompletedInSession: Boolean = false,
        hasPendingSeek: Boolean = false,
        playStartTimeWatchedMs: Long? = null,
    ): LibraryItemState {
        val clampedPos = positionMs.coerceAtLeast(0L)
        val clampedDur = if (durationMs > 0L) durationMs else prevState.durationMs
        val resolvedVideoId = videoId ?: prevState.videoId
        val switchedVideo = prevState.videoId != null &&
            resolvedVideoId != null &&
            prevState.videoId != resolvedVideoId
        val resetPlay = switchedVideo || isNewPlaySession

        val baseTimeWatched = if (resetPlay) 0L else prevState.timeWatchedMs
        val baseOverallTimeWatched = prevState.overallTimeWatchedMs
        val deltaMs = additionalElapsedMs.coerceAtLeast(0L)
        val timeWatched = if (sessionTimeWatchedTargetMs != null) {
            maxOf(baseTimeWatched, sessionTimeWatchedTargetMs.coerceAtLeast(0L))
        } else {
            baseTimeWatched + deltaMs
        }
        val overallTimeWatched = if (sessionOverallTimeWatchedTargetMs != null) {
            maxOf(baseOverallTimeWatched, sessionOverallTimeWatchedTargetMs.coerceAtLeast(0L))
        } else {
            baseOverallTimeWatched + deltaMs
        }
        val alreadyFlagged = alreadyCompletedInSession || (!resetPlay && prevState.flaggedWatched != 0)
        var flaggedWatched = if (alreadyFlagged) 1 else 0
        var timesWatched = prevState.timesWatched
        var watchedBitfield = prevState.watchedBitfield

        val newlyCompleted = clampedDur > 0L &&
            !alreadyFlagged &&
            crossesWatchedThresholdInThisPlay(playStartTimeWatchedMs, timeWatched, clampedDur)
        if (newlyCompleted) {
            flaggedWatched = 1
            timesWatched += 1
            if (resolvedVideoId != null && orderedVideoIds.isNotEmpty() && orderedVideoIds.contains(resolvedVideoId)) {
                val bf = StremioWatchedBitfield.tryConstructAndResize(watchedBitfield, orderedVideoIds)
                if (bf != null && bf.setVideo(resolvedVideoId, true)) {
                    watchedBitfield = bf.serialize()
                }
            }
        }

        val effectiveOffset = if (resetPlay || hasPendingSeek) clampedPos else maxOf(prevState.timeOffsetMs, clampedPos)
        val pastCredits = clampedDur > 0L &&
            isPastCreditsThreshold(effectiveOffset, clampedDur)
        val shouldClearContinueWatching = explicitlyMarkedWatchedInPlay || pastCredits
        return prevState.copy(
            lastWatchedEpochMs = nowEpochMs,
            timeWatchedMs = timeWatched,
            overallTimeWatchedMs = overallTimeWatched,
            timesWatched = timesWatched,
            flaggedWatched = flaggedWatched,
            watchedBitfield = watchedBitfield,
            timeOffsetMs = if (shouldClearContinueWatching) 0L else effectiveOffset,
            durationMs = clampedDur,
            videoId = resolvedVideoId,
        )
    }

    /**
     * Marks a single episode watched/unwatched. Only mutates `watchedBitfield` when the supplied
     * `orderedVideoIds` list is compatible with any existing bitfield (contains both [videoId]
     * and the bitfield's anchor without dropping set bits); if incompatible, preserves
     * `prevState.watchedBitfield` intact.
     */
    fun applyMarkEpisodeWatched(
        prevState: LibraryItemState,
        videoId: String,
        orderedVideoIds: List<String>,
        watched: Boolean,
        nowEpochMs: Long,
    ): LibraryItemState {
        val resolvedVideoId = prevState.videoId ?: videoId
        val matchesResolvedVideo = resolvedVideoId == videoId
        val bf = if (orderedVideoIds.contains(videoId)) {
            StremioWatchedBitfield.tryConstructAndResize(prevState.watchedBitfield, orderedVideoIds)
        } else {
            null
        }
        if (bf == null) {
            return prevState.copy(
                lastWatchedEpochMs = if (watched) nowEpochMs else prevState.lastWatchedEpochMs,
                timesWatched = if (watched) maxOf(1, prevState.timesWatched) else prevState.timesWatched,
                flaggedWatched = if (matchesResolvedVideo) (if (watched) 1 else 0) else prevState.flaggedWatched,
                timeOffsetMs = if (watched && matchesResolvedVideo) 0L else prevState.timeOffsetMs,
                videoId = resolvedVideoId,
                watchedBitfield = prevState.watchedBitfield,
            )
        }

        val wasWatched = bf.getVideo(videoId)
        bf.setVideo(videoId, watched)
        val serialized = bf.serialize()

        val nextTimesWatched = when {
            watched && !wasWatched -> prevState.timesWatched + 1
            !watched && wasWatched -> (prevState.timesWatched - 1).coerceAtLeast(0)
            else -> prevState.timesWatched
        }

        return prevState.copy(
            lastWatchedEpochMs = if (watched) nowEpochMs else prevState.lastWatchedEpochMs,
            timesWatched = nextTimesWatched,
            flaggedWatched = if (matchesResolvedVideo) (if (watched) 1 else 0) else prevState.flaggedWatched,
            timeOffsetMs = if (watched && matchesResolvedVideo) 0L else prevState.timeOffsetMs,
            videoId = resolvedVideoId,
            watchedBitfield = serialized,
        )
    }
}
