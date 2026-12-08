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
        get() = state.timesWatched > 0 || state.timeOffsetMs > 0L || state.overallTimeWatchedMs > 0L || !state.watchedBitfield.isNullOrBlank()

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
    /**
     * Merges a single item pair using `_mtime` LWW.
     *
     * Rules:
     * - Strictly greater `mtimeEpochMs` always wins (handles completion, rewind to earlier position,
     *   tombstone deletion without resurrection, and deliberate re-add after deletion).
     * - Equal `mtimeEpochMs`: prefer a `removed = true` tombstone over non-removed to avoid resurrection;
     *   otherwise incoming remote wins deterministically.
     */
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

    /**
     * Merges local and remote collections into one authoritative map plus the exact deltas
     * needed to bring both sides into agreement.
     */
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
