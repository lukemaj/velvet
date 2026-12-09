package com.velvet.core.model

import kotlinx.serialization.Serializable

/**
 * Runtime-supplied Trakt OAuth application credentials.
 * Never ship shared secrets in public repository or public APKs.
 */
@Serializable
data class TraktClientCredentials(
    val clientId: String,
    val clientSecret: String,
) {
    init {
        require(clientId.isNotBlank()) { "Trakt clientId must not be blank" }
        require(clientSecret.isNotBlank()) { "Trakt clientSecret must not be blank" }
    }

    override fun toString(): String = "TraktClientCredentials(clientId=[REDACTED], clientSecret=[REDACTED])"
}

@Serializable
data class TraktToken(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSec: Long,
    val createdAtEpochSec: Long,
) {
    val expiresAtEpochSec: Long
        get() = createdAtEpochSec + expiresInSec

    fun isExpired(nowEpochSec: Long, skewSec: Long = 300L): Boolean =
        nowEpochSec + skewSec >= expiresAtEpochSec

    override fun toString(): String =
        "TraktToken(expiresAtEpochSec=$expiresAtEpochSec, accessToken=[REDACTED], refreshToken=[REDACTED])"
}

@Serializable
data class TraktDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val expiresInSec: Int,
    val intervalSec: Int,
) {
    override fun toString(): String =
        "TraktDeviceCode(verificationUrl=$verificationUrl, expiresInSec=$expiresInSec, intervalSec=$intervalSec)"
}

@Serializable
data class TraktMediaIds(
    val imdb: String? = null,
    val trakt: Long? = null,
    val tmdb: Long? = null,
    val tvdb: Long? = null,
    val slug: String? = null,
) {
    fun hasAnyTraktMappableId(): Boolean =
        !imdb.isNullOrBlank() || trakt != null || tmdb != null || tvdb != null || !slug.isNullOrBlank()

    fun matches(other: TraktMediaIds): Boolean =
        (!imdb.isNullOrBlank() && imdb.equals(other.imdb, ignoreCase = true)) ||
            (trakt != null && trakt == other.trakt) ||
            (tmdb != null && tmdb == other.tmdb) ||
            (tvdb != null && tvdb == other.tvdb) ||
            (!slug.isNullOrBlank() && slug == other.slug)

    fun primaryContentId(): String =
        imdb?.takeIf { it.isNotBlank() }
            ?: tmdb?.let { "tmdb:$it" }
            ?: trakt?.let { "trakt:$it" }
            ?: tvdb?.let { "tvdb:$it" }
            ?: slug?.takeIf { it.isNotBlank() }
            ?: "unknown"

    override fun toString(): String =
        "TraktMediaIds(primary=${TelemetryRedactor.hashToken(primaryContentId())})"

    companion object {
        fun fromContentId(rawId: String): TraktMediaIds {
            val id = rawId.trim()
            return when {
                id.startsWith("tt", ignoreCase = true) -> TraktMediaIds(imdb = id.substringBefore(':'))
                id.startsWith("tmdb:", ignoreCase = true) -> {
                    val num = id.substringAfter(':').substringBefore(':').toLongOrNull()
                    TraktMediaIds(tmdb = num)
                }
                id.startsWith("trakt:", ignoreCase = true) -> {
                    val num = id.substringAfter(':').substringBefore(':').toLongOrNull()
                    TraktMediaIds(trakt = num)
                }
                id.startsWith("tvdb:", ignoreCase = true) -> {
                    val num = id.substringAfter(':').substringBefore(':').toLongOrNull()
                    TraktMediaIds(tvdb = num)
                }
                else -> TraktMediaIds()
            }
        }
    }
}

@Serializable
enum class TraktMediaType {
    MOVIE,
    SHOW,
    EPISODE,
}

@Serializable
enum class TraktScrobbleAction {
    START,
    PAUSE,
    STOP,
}

@Serializable
data class TraktScrobbleRequest(
    val action: TraktScrobbleAction,
    val mediaType: TraktMediaType,
    val ids: TraktMediaIds,
    val season: Int? = null,
    val episode: Int? = null,
    val progressPercent: Double,
    val sessionId: String,
    val occurredAtEpochMs: Long,
) {
    val idempotencyKey: String
        get() = buildString {
            append(action.name)
            append(':')
            append(mediaType.name)
            append(':')
            append(ids.primaryContentId())
            if (season != null && episode != null) {
                append(":s").append(season).append("e").append(episode)
            }
            append(':').append(sessionId)
        }

    val completesHistoryEntry: Boolean
        get() = action == TraktScrobbleAction.STOP && progressPercent >= COMPLETION_THRESHOLD_PERCENT

    companion object {
        const val COMPLETION_THRESHOLD_PERCENT = 80.0
    }
}

@Serializable
data class TraktScrobbleResult(
    val action: String,
    val progressPercent: Double,
    val historyEntryRecorded: Boolean,
    val alreadyRecorded: Boolean = false,
    val historyId: Long? = null,
    val conflictWatchedAtEpochMs: Long? = null,
    val conflictExpiresAtEpochMs: Long? = null,
)

@Serializable
data class TraktLastActivities(
    val allIso: String? = null,
    val moviesWatchedAtIso: String? = null,
    val moviesWatchlistedAtIso: String? = null,
    val showsWatchlistedAtIso: String? = null,
    val episodesWatchedAtIso: String? = null,
    val listsUpdatedAtIso: String? = null,
)

@Serializable
enum class WatchlistSource {
    TRAKT,
    STREMIO_LIBRARY_FALLBACK,
}

@Serializable
data class WatchlistItem(
    val id: String,
    val type: String,
    val title: String,
    val year: Int? = null,
    val poster: String? = null,
    val ids: TraktMediaIds = TraktMediaIds.fromContentId(id),
    val listedAtEpochMs: Long = 0L,
    val source: WatchlistSource = WatchlistSource.TRAKT,
) {
    /**
     * Matches [contentId] against the item's primary [id] and all known [TraktMediaIds] aliases
     * (IMDb, TMDB, Trakt, TVDB, or slug) so bookmark lookups work across provider ID formats.
     */
    fun matchesContentId(contentId: String): Boolean {
        val trimmed = contentId.trim()
        if (trimmed.isEmpty()) return false
        if (id.equals(trimmed, ignoreCase = true)) return true
        val queryIds = TraktMediaIds.fromContentId(trimmed)
        if (queryIds.hasAnyTraktMappableId()) {
            if (ids.matches(queryIds)) return true
            val itemParsedIds = TraktMediaIds.fromContentId(id)
            if (itemParsedIds.hasAnyTraktMappableId() && itemParsedIds.matches(queryIds)) return true
        }
        if (!ids.slug.isNullOrBlank() && ids.slug.equals(trimmed, ignoreCase = true)) return true
        return false
    }

    override fun toString(): String =
        "WatchlistItem(id=${TelemetryRedactor.hashToken(id)}, type=$type, source=$source)"
}

@Serializable
data class PersonalList(
    val id: String,
    val slug: String,
    val name: String,
    val description: String? = null,
    val itemCount: Int = 0,
    val updatedAtEpochMs: Long = 0L,
    val enabledOnHome: Boolean = false,
) {
    override fun toString(): String =
        "PersonalList(id=$id, itemCount=$itemCount, enabledOnHome=$enabledOnHome)"
}

@Serializable
data class PersonalListItem(
    val listId: String,
    val rank: Int,
    val id: String,
    val type: String,
    val title: String,
    val year: Int? = null,
    val poster: String? = null,
    val ids: TraktMediaIds = TraktMediaIds.fromContentId(id),
    val listedAtEpochMs: Long = 0L,
) {
    override fun toString(): String =
        "PersonalListItem(listId=$listId, rank=$rank, id=${TelemetryRedactor.hashToken(id)}, type=$type)"
}

sealed interface ScrobbleDecision {
    data object SendDirectToTrakt : ScrobbleDecision
    data class Skip(val reason: String) : ScrobbleDecision
}

/**
 * Velvet always scrobbles plays made in Velvet directly to Trakt (one entry per Velvet play),
 * regardless of whether the user's Stremio account has Trakt linked (Stremio's backend only
 * scrobbles plays made inside Stremio's own apps via `traktPlaying`/`traktPaused` events).
 * Completed scrobble session keys prevent duplicate Trakt history entries on offline replay.
 */
object TraktScrobblePolicy {
    fun evaluate(
        traktConnected: Boolean,
        request: TraktScrobbleRequest,
        completedSessionKeys: Set<String>,
    ): ScrobbleDecision {
        if (!traktConnected) {
            return ScrobbleDecision.Skip("trakt_disconnected")
        }
        if (!request.ids.hasAnyTraktMappableId()) {
            return ScrobbleDecision.Skip("unmapped_trakt_id")
        }
        if (request.completesHistoryEntry && request.idempotencyKey in completedSessionKeys) {
            return ScrobbleDecision.Skip("duplicate_completion_already_recorded")
        }
        return ScrobbleDecision.SendDirectToTrakt
    }
}

data class WatchlistTogglePlan(
    val addToWatchlist: Boolean,
    val traktMutation: TraktWatchlistMutation?,
    val unmappedForTrakt: Boolean,
    val stremioLibraryMutation: StremioLibraryItem,
    val markAsVelvetAddedMirror: Boolean,
)

@Serializable
data class TraktWatchlistMutation(
    val add: Boolean,
    val itemId: String,
    val type: String,
    val ids: TraktMediaIds,
    val createdAtEpochMs: Long,
)

data class ExternalTraktReconciliation(
    val authoritativeWatchlist: List<WatchlistItem>,
    val stremioMirrorRemovals: List<StremioLibraryItem>,
    val remainingVelvetMirrorIds: Set<String>,
)

/**
 * Source-of-truth & conflict rules for Watchlist sync (Issue #4):
 * - When Trakt is connected, Trakt Watchlist is authoritative for Watchlist membership.
 * - When Trakt is disconnected, Velvet falls back to Stremio Library (`!removed && !temp`).
 * - Explicit Velvet toggles dual-write: Trakt Watchlist AND Stremio Library (`_mtime`, `removed: false/true`).
 * - External Trakt changes update Velvet's Watchlist row without deleting Stremio watched history
 *   (removing an unwatched Velvet-added Stremio mirror only when no watch progress exists).
 * - External Stremio Library changes sync via `_mtime` LWW without bulk-importing or resurrecting
 *   watched Stremio Library entries onto Trakt Watchlist.
 */
object WatchlistSyncEngine {
    fun buildTogglePlan(
        item: MetaPreview,
        addToWatchlist: Boolean,
        traktConnected: Boolean,
        existingLibraryItem: StremioLibraryItem?,
        nowEpochMs: Long,
        explicitIds: TraktMediaIds? = null,
    ): WatchlistTogglePlan {
        val ids = explicitIds?.takeIf { it.hasAnyTraktMappableId() }
            ?: TraktMediaIds.fromContentId(item.id)
        val unmappedForTrakt = traktConnected && !ids.hasAnyTraktMappableId()
        val traktMutation = if (traktConnected && !unmappedForTrakt) {
            TraktWatchlistMutation(
                add = addToWatchlist,
                itemId = item.id,
                type = item.type,
                ids = ids,
                createdAtEpochMs = nowEpochMs,
            )
        } else {
            null
        }

        val updatedLibraryItem = if (existingLibraryItem != null) {
            existingLibraryItem.copy(
                name = item.name.ifBlank { existingLibraryItem.name },
                poster = item.poster ?: existingLibraryItem.poster,
                removed = !addToWatchlist,
                temp = false,
                mtimeEpochMs = maxOf(nowEpochMs, existingLibraryItem.mtimeEpochMs + 1L),
            )
        } else {
            StremioLibraryItem(
                id = item.id,
                name = item.name,
                type = item.type,
                poster = item.poster,
                posterShape = item.posterShape,
                removed = !addToWatchlist,
                temp = false,
                ctimeEpochMs = nowEpochMs,
                mtimeEpochMs = nowEpochMs,
            )
        }

        return WatchlistTogglePlan(
            addToWatchlist = addToWatchlist,
            traktMutation = traktMutation,
            unmappedForTrakt = unmappedForTrakt,
            stremioLibraryMutation = updatedLibraryItem,
            markAsVelvetAddedMirror = addToWatchlist && traktConnected && !unmappedForTrakt &&
                (existingLibraryItem == null || existingLibraryItem.removed),
        )
    }

    fun reconcileExternalTraktWatchlist(
        traktWatchlist: List<WatchlistItem>,
        localLibrary: Map<String, StremioLibraryItem>,
        velvetAddedMirrorIds: Set<String>,
        nowEpochMs: Long,
        pendingTraktAddIds: Set<String> = emptySet(),
        velvetMirrorMatchedIds: Map<String, TraktMediaIds> = emptyMap(),
    ): ExternalTraktReconciliation {
        val mirrorRemovals = mutableListOf<StremioLibraryItem>()
        val remainingMirrors = LinkedHashSet<String>()

        fun isPresentInTraktWatchlist(mirrorId: String, libraryItem: StremioLibraryItem?): Boolean {
            val storedIds = velvetMirrorMatchedIds[mirrorId]
            val parsedIds = TraktMediaIds.fromContentId(mirrorId)
            val mirrorType = normalizeMediaType(libraryItem?.type)
            return traktWatchlist.any { traktItem ->
                val sameType = mirrorType == null || mirrorType == normalizeMediaType(traktItem.type)
                sameType && (
                    traktItem.id == mirrorId ||
                        (storedIds != null && storedIds.hasAnyTraktMappableId() && storedIds.matches(traktItem.ids)) ||
                        (parsedIds.hasAnyTraktMappableId() && parsedIds.matches(traktItem.ids))
                    )
            }
        }

        for (mirrorId in velvetAddedMirrorIds) {
            val existing = localLibrary[mirrorId]
            val isStillPendingAdd = mirrorId in pendingTraktAddIds
            if (isStillPendingAdd || isPresentInTraktWatchlist(mirrorId, existing)) {
                remainingMirrors.add(mirrorId)
            } else if (existing != null && !existing.removed && !existing.hasWatchProgressOrHistory) {
                mirrorRemovals.add(
                    existing.copy(
                        removed = true,
                        temp = false,
                        mtimeEpochMs = maxOf(nowEpochMs, existing.mtimeEpochMs + 1L),
                    ),
                )
            }
        }

        return ExternalTraktReconciliation(
            authoritativeWatchlist = traktWatchlist.map { it.copy(source = WatchlistSource.TRAKT) },
            stremioMirrorRemovals = mirrorRemovals,
            remainingVelvetMirrorIds = remainingMirrors,
        )
    }

    private fun normalizeMediaType(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "movie" -> "movie"
        "series", "show" -> "series"
        else -> null
    }

    fun fallbackWatchlistFromStremioLibrary(
        libraryItems: Collection<StremioLibraryItem>,
    ): List<WatchlistItem> =
        LibrarySyncMerger.activeLibrary(libraryItems).map { item ->
            WatchlistItem(
                id = item.id,
                type = item.type,
                title = item.name,
                poster = item.poster,
                ids = TraktMediaIds.fromContentId(item.id),
                listedAtEpochMs = item.ctimeEpochMs ?: item.mtimeEpochMs,
                source = WatchlistSource.STREMIO_LIBRARY_FALLBACK,
            )
        }
}
