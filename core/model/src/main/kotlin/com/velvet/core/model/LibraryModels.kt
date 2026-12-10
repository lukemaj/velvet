package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
data class StremioQrLinkCode(val code: String, val link: String, val qrCodeUrl: String) {
    override fun toString(): String = "StremioQrLinkCode(code=${TelemetryRedactor.hashToken(code)})"
}

@Serializable
data class StremioUser(
    val id: String,
    val email: String? = null,
    val traktLinked: Boolean = false,
    val traktExpiresAtEpochSec: Long? = null,
    val lastModifiedIso: String? = null,
) {
    override fun toString(): String = "StremioUser(id=${TelemetryRedactor.hashToken(id)}, traktLinked=$traktLinked)"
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
    val rawWireJson: String? = null,
) {
    val isInLibrary: Boolean get() = !removed && !temp
    val isWatched: Boolean get() = state.timesWatched > 0
    val isInContinueWatching: Boolean get() = type != "other" && (!removed || temp) && state.timeOffsetMs > 0L
    val progressFraction: Float
        get() = if (state.timeOffsetMs > 0L && state.durationMs > 0L) (state.timeOffsetMs.toDouble() / state.durationMs.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
    val hasWatchProgressOrHistory: Boolean
        get() = state.timesWatched > 0 || state.timeOffsetMs > 0L || state.overallTimeWatchedMs > 0L || !state.watchedBitfield.isNullOrBlank()

    override fun toString(): String =
        "StremioLibraryItem(id=${TelemetryRedactor.hashToken(id)}, type=$type, removed=$removed, temp=$temp, mtime=$mtimeEpochMs)"
}

data class LibraryMergeResult(
    val merged: Map<String, StremioLibraryItem>,
    val toPushRemote: List<StremioLibraryItem>,
    val updatedLocally: List<StremioLibraryItem>,
)

/** Stremio `_mtime` LWW library merge with `removed: true` tombstone preservation. */
object LibrarySyncMerger {
    fun resolveConflict(local: StremioLibraryItem, remote: StremioLibraryItem): StremioLibraryItem {
        require(local.id == remote.id) { "Cannot merge library items with different ids" }
        return when {
            remote.mtimeEpochMs > local.mtimeEpochMs -> remote
            local.mtimeEpochMs > remote.mtimeEpochMs -> local
            local.removed && !remote.removed -> local
            else -> remote
        }
    }

    fun merge(localItems: Map<String, StremioLibraryItem>, remoteItems: Map<String, StremioLibraryItem>): LibraryMergeResult {
        val allIds = LinkedHashSet<String>(localItems.size + remoteItems.size).apply { addAll(localItems.keys); addAll(remoteItems.keys) }
        val merged = LinkedHashMap<String, StremioLibraryItem>(allIds.size)
        val toPushRemote = mutableListOf<StremioLibraryItem>()
        val updatedLocally = mutableListOf<StremioLibraryItem>()
        for (id in allIds) {
            val local = localItems[id]; val remote = remoteItems[id]
            when {
                local != null && remote == null -> { merged[id] = local; toPushRemote.add(local) }
                local == null && remote != null -> { merged[id] = remote; updatedLocally.add(remote) }
                local != null && remote != null -> {
                    val winner = resolveConflict(local, remote)
                    merged[id] = winner
                    if (winner == local && local != remote) toPushRemote.add(local)
                    else if (winner == remote && remote != local) updatedLocally.add(remote)
                }
            }
        }
        return LibraryMergeResult(merged, toPushRemote, updatedLocally)
    }

    fun continueWatching(items: Collection<StremioLibraryItem>): List<StremioLibraryItem> =
        items.asSequence().filter { it.isInContinueWatching }.sortedByDescending { it.state.lastWatchedEpochMs ?: it.mtimeEpochMs }.toList()

    fun activeLibrary(items: Collection<StremioLibraryItem>): List<StremioLibraryItem> =
        items.asSequence().filter { it.isInLibrary }.sortedByDescending { it.mtimeEpochMs }.toList()
}

data class ProgressUpdateResult(val state: LibraryItemState, val lastPlaybackPositionMs: Long, val newlyCompleted: Boolean)

/** Pure watch-progress and watched-bitfield transitions matching `Stremio/stremio-core`. */
object LibraryProgressCalculator {
    const val WATCHED_THRESHOLD_COEF = 0.7
    const val CREDITS_THRESHOLD_COEF = 0.9

    fun crossesWatchedThresholdInThisPlay(playStartTimeWatchedMs: Long?, timeWatchedMs: Long, durationMs: Long): Boolean =
        isPastWatchedThreshold(timeWatchedMs, durationMs) && (playStartTimeWatchedMs == null || !isPastWatchedThreshold(playStartTimeWatchedMs, durationMs))

    fun isPastWatchedThreshold(timeMs: Long, durationMs: Long): Boolean = timeMs * 10L > durationMs * 7L
    fun isPastCreditsThreshold(offsetMs: Long, durationMs: Long): Boolean = offsetMs * 10L > durationMs * 9L

    private fun advanceWatchState(
        prevState: LibraryItemState,
        clampedDur: Long,
        resolvedVideoId: String?,
        resetPlay: Boolean,
        timeWatched: Long,
        overallTimeWatched: Long,
        nowEpochMs: Long,
        nextOffset: Long,
        orderedVideoIds: List<String>,
        alreadyCompletedInSession: Boolean,
        playStartTimeWatchedMs: Long?,
    ): Pair<LibraryItemState, Boolean> {
        val alreadyFlagged = alreadyCompletedInSession || (!resetPlay && prevState.flaggedWatched != 0)
        var flaggedWatched = if (alreadyFlagged) 1 else 0
        var timesWatched = prevState.timesWatched
        var watchedBitfield = prevState.watchedBitfield
        val newlyCompleted = clampedDur > 0L && !alreadyFlagged && crossesWatchedThresholdInThisPlay(playStartTimeWatchedMs, timeWatched, clampedDur)
        if (newlyCompleted) {
            flaggedWatched = 1
            timesWatched += 1
            if (resolvedVideoId != null && orderedVideoIds.contains(resolvedVideoId)) {
                val bf = StremioWatchedBitfield.tryConstructAndResize(watchedBitfield, orderedVideoIds)
                if (bf != null && bf.setVideo(resolvedVideoId, true)) watchedBitfield = bf.serialize()
            }
        }
        return prevState.copy(
            lastWatchedEpochMs = nowEpochMs, timeWatchedMs = timeWatched, timeOffsetMs = nextOffset,
            overallTimeWatchedMs = overallTimeWatched, timesWatched = timesWatched, flaggedWatched = flaggedWatched,
            durationMs = clampedDur, videoId = resolvedVideoId, watchedBitfield = watchedBitfield,
        ) to newlyCompleted
    }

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
        val resetPlay = (prevState.videoId != null && prevState.videoId != videoId) || isNewPlaySession
        val baseTimeWatched = if (resetPlay) 0L else prevState.timeWatchedMs
        val baseOverall = prevState.overallTimeWatchedMs
        val (timeWatched, overallTimeWatched) = if (sessionTimeWatchedTargetMs != null && sessionOverallTimeWatchedTargetMs != null) {
            maxOf(baseTimeWatched, sessionTimeWatchedTargetMs.coerceAtLeast(0L)) to maxOf(baseOverall, sessionOverallTimeWatchedTargetMs.coerceAtLeast(0L))
        } else {
            val elapsedMs = explicitElapsedMs?.coerceAtLeast(0L) ?: when {
                resetPlay || isSeek || previousPlaybackPositionMs == null -> 0L
                else -> (clampedPos - previousPlaybackPositionMs).coerceAtLeast(0L)
            }
            (baseTimeWatched + elapsedMs) to (baseOverall + elapsedMs)
        }
        val nextOffset = if (resetPlay || isSeek || previousPlaybackPositionMs == null) clampedPos else maxOf(prevState.timeOffsetMs, clampedPos)
        val (state, newlyCompleted) = advanceWatchState(
            prevState, clampedDur, videoId, resetPlay, timeWatched, overallTimeWatched,
            nowEpochMs, nextOffset, orderedVideoIds, alreadyCompletedInSession, playStartTimeWatchedMs,
        )
        return ProgressUpdateResult(state, clampedPos, newlyCompleted)
    }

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
        val resetPlay = (prevState.videoId != null && resolvedVideoId != null && prevState.videoId != resolvedVideoId) || isNewPlaySession
        val baseTimeWatched = if (resetPlay) 0L else prevState.timeWatchedMs
        val deltaMs = additionalElapsedMs.coerceAtLeast(0L)
        val timeWatched = sessionTimeWatchedTargetMs?.let { maxOf(baseTimeWatched, it.coerceAtLeast(0L)) } ?: (baseTimeWatched + deltaMs)
        val overallTimeWatched = sessionOverallTimeWatchedTargetMs?.let { maxOf(prevState.overallTimeWatchedMs, it.coerceAtLeast(0L)) } ?: (prevState.overallTimeWatchedMs + deltaMs)
        val effectiveOffset = if (resetPlay || hasPendingSeek) clampedPos else maxOf(prevState.timeOffsetMs, clampedPos)
        val nextOffset = if (explicitlyMarkedWatchedInPlay || (clampedDur > 0L && isPastCreditsThreshold(effectiveOffset, clampedDur))) 0L else effectiveOffset
        return advanceWatchState(
            prevState, clampedDur, resolvedVideoId, resetPlay, timeWatched, overallTimeWatched,
            nowEpochMs, nextOffset, orderedVideoIds, alreadyCompletedInSession, playStartTimeWatchedMs,
        ).first
    }

    fun applyMarkEpisodeWatched(
        prevState: LibraryItemState,
        videoId: String,
        orderedVideoIds: List<String>,
        watched: Boolean,
        nowEpochMs: Long,
    ): LibraryItemState {
        val resolvedVideoId = prevState.videoId ?: videoId
        val matchesResolved = resolvedVideoId == videoId
        val bf = if (orderedVideoIds.contains(videoId)) StremioWatchedBitfield.tryConstructAndResize(prevState.watchedBitfield, orderedVideoIds) else null
        val (nextTimesWatched, nextBitfield) = if (bf == null) {
            (if (watched) maxOf(1, prevState.timesWatched) else prevState.timesWatched) to prevState.watchedBitfield
        } else {
            val wasWatched = bf.getVideo(videoId)
            bf.setVideo(videoId, watched)
            val nextTimes = when {
                watched && !wasWatched -> prevState.timesWatched + 1
                !watched && wasWatched -> (prevState.timesWatched - 1).coerceAtLeast(0)
                else -> prevState.timesWatched
            }
            nextTimes to bf.serialize()
        }
        return prevState.copy(
            lastWatchedEpochMs = if (watched) nowEpochMs else prevState.lastWatchedEpochMs,
            timesWatched = nextTimesWatched,
            flaggedWatched = if (matchesResolved) (if (watched) 1 else 0) else prevState.flaggedWatched,
            timeOffsetMs = if (watched && matchesResolved) 0L else prevState.timeOffsetMs,
            videoId = resolvedVideoId,
            watchedBitfield = nextBitfield,
        )
    }
}
