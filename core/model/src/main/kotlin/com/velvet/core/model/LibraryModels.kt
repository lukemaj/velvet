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

/**
 * Pure watch-progress and watched-bitfield transitions matching `Stremio/stremio-core`
 * `src/models/player.rs` (elapsed delta `max(0, pos - prevOffset)`, single completion per play
 * gated on `flaggedWatched == 0`, and Stremio watched bitfield updates).
 */
object LibraryProgressCalculator {
    const val COMPLETION_THRESHOLD = 0.85

    fun applyProgress(
        prevState: LibraryItemState,
        positionMs: Long,
        durationMs: Long,
        videoId: String,
        nowEpochMs: Long,
        orderedVideoIds: List<String> = emptyList(),
    ): LibraryItemState {
        val clampedPos = positionMs.coerceAtLeast(0L)
        val clampedDur = if (durationMs > 0L) durationMs else prevState.durationMs

        val switchedVideo = prevState.videoId != null && prevState.videoId != videoId
        var timeWatched = if (switchedVideo) 0L else prevState.timeWatchedMs
        var overallTimeWatched = prevState.overallTimeWatchedMs
        var flaggedWatched = if (switchedVideo) 0 else prevState.flaggedWatched
        var timesWatched = prevState.timesWatched
        var watchedBitfield = prevState.watchedBitfield

        val elapsedMs = if (switchedVideo) {
            clampedPos
        } else {
            (clampedPos - prevState.timeOffsetMs).coerceAtLeast(0L)
        }
        timeWatched += elapsedMs
        overallTimeWatched += elapsedMs

        val reachedThreshold = clampedDur > 0L && (clampedPos.toDouble() / clampedDur.toDouble()) >= COMPLETION_THRESHOLD
        val newlyCompleted = reachedThreshold && flaggedWatched == 0
        if (newlyCompleted) {
            flaggedWatched = 1
            timesWatched += 1
            if (orderedVideoIds.isNotEmpty()) {
                val bf = StremioWatchedBitfield.constructAndResize(watchedBitfield, orderedVideoIds)
                if (bf.setVideo(videoId, true)) {
                    watchedBitfield = bf.serialize()
                }
            }
        }

        val nextOffset = if (newlyCompleted) 0L else clampedPos

        return prevState.copy(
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
    }

    fun applyMarkEpisodeWatched(
        prevState: LibraryItemState,
        videoId: String,
        orderedVideoIds: List<String>,
        watched: Boolean,
        nowEpochMs: Long,
    ): LibraryItemState {
        val ids = if (orderedVideoIds.contains(videoId)) {
            orderedVideoIds
        } else {
            orderedVideoIds + videoId
        }
        val bf = StremioWatchedBitfield.constructAndResize(prevState.watchedBitfield, ids)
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
            flaggedWatched = if (watched && prevState.videoId == videoId) 1 else if (!watched && prevState.videoId == videoId) 0 else prevState.flaggedWatched,
            timeOffsetMs = if (watched && prevState.videoId == videoId) 0L else prevState.timeOffsetMs,
            videoId = prevState.videoId ?: videoId,
            watchedBitfield = serialized,
        )
    }
}
