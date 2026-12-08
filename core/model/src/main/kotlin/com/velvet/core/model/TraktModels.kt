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
    fun primaryContentId(): String =
        imdb?.takeIf { it.isNotBlank() }
            ?: tmdb?.let { "tmdb:$it" }
            ?: trakt?.let { "trakt:$it" }
            ?: slug?.takeIf { it.isNotBlank() }
            ?: "unknown"

    override fun toString(): String =
        "TraktMediaIds(primary=${TelemetryRedactor.hashToken(primaryContentId())})"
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
    val ids: TraktMediaIds = TraktMediaIds(imdb = id.takeIf { it.startsWith("tt") }),
    val listedAtEpochMs: Long = 0L,
    val source: WatchlistSource = WatchlistSource.TRAKT,
) {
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
    val ids: TraktMediaIds = TraktMediaIds(imdb = id.takeIf { it.startsWith("tt") }),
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
 * Prevents duplicate Trakt history entries by:
 * 1. Disabling direct Trakt scrobbling by default when the connected Stremio account
 *    already has Trakt linked (unless the user explicitly overrides).
 * 2. Tracking completed scrobble session keys so offline queue replay never produces
 *    more than one Trakt history entry for a single play.
 */
object TraktScrobblePolicy {
    fun evaluate(
        traktConnected: Boolean,
        stremioTraktLinked: Boolean,
        overrideDirectScrobbleWhenStremioLinked: Boolean,
        request: TraktScrobbleRequest,
        completedSessionKeys: Set<String>,
    ): ScrobbleDecision {
        if (!traktConnected) {
            return ScrobbleDecision.Skip("trakt_disconnected")
        }
        if (stremioTraktLinked && !overrideDirectScrobbleWhenStremioLinked) {
            return ScrobbleDecision.Skip("stremio_trakt_linked_guard")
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
    ): WatchlistTogglePlan {
        val ids = TraktMediaIds(imdb = item.id.takeIf { it.startsWith("tt") })
        val traktMutation = if (traktConnected) {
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
            stremioLibraryMutation = updatedLibraryItem,
            markAsVelvetAddedMirror = addToWatchlist && traktConnected && (existingLibraryItem == null || existingLibraryItem.removed),
        )
    }

    fun reconcileExternalTraktWatchlist(
        traktWatchlist: List<WatchlistItem>,
        localLibrary: Map<String, StremioLibraryItem>,
        velvetAddedMirrorIds: Set<String>,
        nowEpochMs: Long,
    ): ExternalTraktReconciliation {
        val traktIds = traktWatchlist.map { it.id }.toSet()
        val mirrorRemovals = mutableListOf<StremioLibraryItem>()
        val remainingMirrors = LinkedHashSet<String>()

        for (mirrorId in velvetAddedMirrorIds) {
            if (mirrorId in traktIds) {
                remainingMirrors.add(mirrorId)
            } else {
                val existing = localLibrary[mirrorId]
                if (existing != null && !existing.removed && !existing.hasWatchProgressOrHistory) {
                    mirrorRemovals.add(
                        existing.copy(
                            removed = true,
                            temp = false,
                            mtimeEpochMs = maxOf(nowEpochMs, existing.mtimeEpochMs + 1L),
                        ),
                    )
                }
            }
        }

        return ExternalTraktReconciliation(
            authoritativeWatchlist = traktWatchlist.map { it.copy(source = WatchlistSource.TRAKT) },
            stremioMirrorRemovals = mirrorRemovals,
            remainingVelvetMirrorIds = remainingMirrors,
        )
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
                ids = TraktMediaIds(imdb = item.id.takeIf { it.startsWith("tt") }),
                listedAtEpochMs = item.ctimeEpochMs ?: item.mtimeEpochMs,
                source = WatchlistSource.STREMIO_LIBRARY_FALLBACK,
            )
        }
}
