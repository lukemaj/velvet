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

    /**
     * The single canonical Stremio content id for a Trakt row: the IMDb `tt` id when present,
     * else `tmdb:<n>` (then `trakt:<n>`, `tvdb:<n>` for rows Trakt cannot map to either).
     * Slugs are never identities.
     */
    fun canonicalContentId(): String? =
        imdb?.trim()?.takeIf { it.isNotEmpty() }
            ?: tmdb?.let { "tmdb:$it" }
            ?: trakt?.let { "trakt:$it" }
            ?: tvdb?.let { "tvdb:$it" }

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
    /** Trakt server clock from the response `Date` header (second precision), when present. */
    val serverDateEpochMs: Long? = null,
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

/**
 * Exact identity of a watchlist entry: the normalized media type (`movie` or `series`) plus the
 * canonical Stremio content id the UI and addons use for that title. Lookups, toggles, queued
 * Trakt intents and sync all match on this key only; Trakt ids are send data, never aliases.
 */
@Serializable
data class WatchlistKey(
    val type: String,
    val contentId: String,
) {
    /** Stable string form used for Room primary keys and queue dedupe keys. */
    val storageKey: String
        get() = "$type|$contentId"

    override fun toString(): String = "WatchlistKey(type=$type, id=${TelemetryRedactor.hashToken(contentId)})"

    companion object {
        fun normalizeType(raw: String): String = when (val t = raw.trim().lowercase()) {
            "show", "series" -> "series"
            else -> t
        }

        fun of(type: String, contentId: String): WatchlistKey =
            WatchlistKey(type = normalizeType(type), contentId = contentId.trim())
    }
}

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
    /** Exact watchlist identity: (normalized type, canonical Stremio content id). */
    val key: WatchlistKey
        get() = WatchlistKey.of(type, id)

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
    /** Display data to restore the watchlist row if Trakt refuses a removal for good. */
    val title: String? = null,
    val poster: String? = null,
    /** D-6: Stremio user the intent was created under; a flush under another account drops it. */
    val stremioUserId: String? = null,
    /** False when created before Stremio credentials were readable in this process (resolved on flush). */
    val stremioOwnerKnown: Boolean = true,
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
                // Removing a bookmark leaves Continue Watching alone: a row with a resume point goes
                // back to a temp row (how an in-progress title outside the library is stored), so
                // it stays in Continue Watching; a row without one is simply removed.
                temp = !addToWatchlist && existingLibraryItem.state.timeOffsetMs > 0L,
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

    /**
     * Maps each Trakt watchlist row to exactly one canonical [WatchlistKey]:
     * - By default the IMDb `tt` id, else `tmdb:<n>` (see [TraktMediaIds.canonicalContentId]), with the
     *   row's own type, so a movie and a show sharing a TMDB number never collide.
     * - A row instead keeps the id of a Velvet-known entry in [knownLocal] when a same-type entry
     *   was sent to Trakt with ids naming that row (several: the one in [velvetBookmarkedKeys], then
     *   the newest, then the smallest id) (a title bookmarked under `tmdb:<n>` stays
     *   bookmarked under that id after Trakt reports its IMDb id). This runs only here, at sync time,
     *   to pick the row's single id; lookups and toggles never match across ids.
     * The returned rows carry Trakt's full ids as send data for later removals. Rows without any
     * canonical id are dropped; duplicate keys keep the first row.
     */
    fun canonicalizeTraktWatchlist(
        traktRows: List<WatchlistItem>,
        knownLocal: List<WatchlistItem>,
        velvetBookmarkedKeys: Set<WatchlistKey> = emptySet(),
    ): List<WatchlistItem> {
        val result = LinkedHashMap<WatchlistKey, WatchlistItem>()
        for (row in traktRows) {
            val rowType = WatchlistKey.normalizeType(row.type)
            val identified = knownLocal.filter { local ->
                local.key.type == rowType &&
                    local.ids.hasAnyTraktMappableId() &&
                    local.ids.matches(row.ids)
            }
            // Several known entries can name one Trakt title; keep the one the user bookmarked in
            // Velvet (mirror or intent), then the newest, then the smallest id, so the choice is
            // deterministic and the user's own key never disappears.
            val preferred = identified.minWithOrNull(
                compareBy<WatchlistItem>({ it.key !in velvetBookmarkedKeys }, { -it.listedAtEpochMs }, { it.id }),
            )
            val canonicalId = preferred?.id
                ?: row.ids.canonicalContentId()
                ?: continue
            val canonical = row.copy(id = canonicalId, type = rowType, source = WatchlistSource.TRAKT)
            result.putIfAbsent(canonical.key, canonical)
        }
        return result.values.toList()
    }

    /**
     * Decides which Velvet-added Stremio mirrors to tombstone after an external Trakt removal.
     * [traktWatchlist] must already be canonicalized. A mirror stays when its own key is on Trakt,
     * when it is [protectedKeys] (a pending or just-sent Velvet intent), or, conservatively, when a
     * same-type Trakt row still carries the exact ids Velvet sent for it. Only unwatched mirrors are
     * removed, so Stremio watch history is never deleted.
     */
    fun reconcileExternalTraktWatchlist(
        traktWatchlist: List<WatchlistItem>,
        localLibrary: Map<String, StremioLibraryItem>,
        velvetAddedMirrorIds: Set<String>,
        nowEpochMs: Long,
        protectedKeys: Set<WatchlistKey> = emptySet(),
        velvetMirrorMatchedIds: Map<String, TraktMediaIds> = emptyMap(),
    ): ExternalTraktReconciliation {
        val mirrorRemovals = mutableListOf<StremioLibraryItem>()
        val remainingMirrors = LinkedHashSet<String>()
        val traktKeys = traktWatchlist.map { it.key }.toSet()

        for (mirrorId in velvetAddedMirrorIds) {
            val existing = localLibrary[mirrorId]
            if (existing == null) continue
            val mirrorKey = WatchlistKey.of(existing.type, mirrorId)
            val sentIds = velvetMirrorMatchedIds[mirrorId]
            val stillOnTrakt = mirrorKey in traktKeys ||
                (sentIds != null && sentIds.hasAnyTraktMappableId() &&
                    traktWatchlist.any { it.key.type == mirrorKey.type && sentIds.matches(it.ids) })
            if (mirrorKey in protectedKeys || stillOnTrakt) {
                remainingMirrors.add(mirrorId)
            } else if (!existing.removed && !existing.hasWatchProgressOrHistory) {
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
