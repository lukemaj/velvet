package com.velvet.core.model

import kotlinx.serialization.Serializable

/** Runtime-supplied Trakt OAuth application credentials; never ship shared secrets. */
@Serializable
data class TraktClientCredentials(val clientId: String, val clientSecret: String) {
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
    val expiresAtEpochSec: Long get() = createdAtEpochSec + expiresInSec
    fun isExpired(nowEpochSec: Long, skewSec: Long = 300L): Boolean = nowEpochSec + skewSec >= expiresAtEpochSec
    override fun toString(): String = "TraktToken(expiresAtEpochSec=$expiresAtEpochSec, accessToken=[REDACTED], refreshToken=[REDACTED])"
}

@Serializable
data class TraktDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val expiresInSec: Int,
    val intervalSec: Int,
) {
    override fun toString(): String = "TraktDeviceCode(verificationUrl=$verificationUrl, expiresInSec=$expiresInSec, intervalSec=$intervalSec)"
}

@Serializable
data class TraktMediaIds(
    val imdb: String? = null,
    val trakt: Long? = null,
    val tmdb: Long? = null,
    val tvdb: Long? = null,
    val slug: String? = null,
) {
    fun hasAnyTraktMappableId(): Boolean = !imdb.isNullOrBlank() || trakt != null || tmdb != null || tvdb != null || !slug.isNullOrBlank()
    fun matches(other: TraktMediaIds): Boolean =
        (!imdb.isNullOrBlank() && imdb.equals(other.imdb, ignoreCase = true)) ||
            (trakt != null && trakt == other.trakt) || (tmdb != null && tmdb == other.tmdb) ||
            (tvdb != null && tvdb == other.tvdb) || (!slug.isNullOrBlank() && slug == other.slug)
    fun primaryContentId(): String = canonicalContentId() ?: slug?.takeIf { it.isNotBlank() } ?: "unknown"
    fun canonicalContentId(): String? =
        imdb?.trim()?.takeIf { it.isNotEmpty() } ?: tmdb?.let { "tmdb:$it" } ?: trakt?.let { "trakt:$it" } ?: tvdb?.let { "tvdb:$it" }
    override fun toString(): String = "TraktMediaIds(primary=${TelemetryRedactor.hashToken(primaryContentId())})"

    companion object {
        fun fromContentId(rawId: String): TraktMediaIds {
            val id = rawId.trim()
            fun num() = id.substringAfter(':').substringBefore(':').toLongOrNull()
            return when {
                id.startsWith("tt", ignoreCase = true) -> TraktMediaIds(imdb = id.substringBefore(':'))
                id.startsWith("tmdb:", ignoreCase = true) -> TraktMediaIds(tmdb = num())
                id.startsWith("trakt:", ignoreCase = true) -> TraktMediaIds(trakt = num())
                id.startsWith("tvdb:", ignoreCase = true) -> TraktMediaIds(tvdb = num())
                else -> TraktMediaIds()
            }
        }
    }
}

@Serializable enum class TraktMediaType { MOVIE, SHOW, EPISODE }
@Serializable enum class TraktScrobbleAction { START, PAUSE, STOP }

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
            append(action.name).append(':').append(mediaType.name).append(':').append(ids.primaryContentId())
            if (season != null && episode != null) append(":s").append(season).append("e").append(episode)
            append(':').append(sessionId)
        }
    val completesHistoryEntry: Boolean get() = action == TraktScrobbleAction.STOP && progressPercent >= COMPLETION_THRESHOLD_PERCENT
    companion object { const val COMPLETION_THRESHOLD_PERCENT = 80.0 }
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

/** Exact watchlist identity: normalized media type (`movie` or `series`) plus canonical Stremio content id. */
@Serializable
data class WatchlistKey(val type: String, val contentId: String) {
    val storageKey: String get() = "$type|$contentId"
    override fun toString(): String = "WatchlistKey(type=$type, id=${TelemetryRedactor.hashToken(contentId)})"
    companion object {
        fun normalizeType(raw: String): String = when (val t = raw.trim().lowercase()) { "show", "series" -> "series"; else -> t }
        fun of(type: String, contentId: String): WatchlistKey = WatchlistKey(normalizeType(type), contentId.trim())
    }
}

@Serializable enum class WatchlistSource { TRAKT, STREMIO_LIBRARY_FALLBACK }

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
    val key: WatchlistKey get() = WatchlistKey.of(type, id)
    override fun toString(): String = "WatchlistItem(id=${TelemetryRedactor.hashToken(id)}, type=$type, source=$source)"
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
    override fun toString(): String = "PersonalList(id=$id, itemCount=$itemCount, enabledOnHome=$enabledOnHome)"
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
    override fun toString(): String = "PersonalListItem(listId=$listId, rank=$rank, id=${TelemetryRedactor.hashToken(id)}, type=$type)"
}

sealed interface ScrobbleDecision {
    data object SendDirectToTrakt : ScrobbleDecision
    data class Skip(val reason: String) : ScrobbleDecision
}

object TraktScrobblePolicy {
    fun evaluate(traktConnected: Boolean, request: TraktScrobbleRequest, completedSessionKeys: Set<String>): ScrobbleDecision = when {
        !traktConnected -> ScrobbleDecision.Skip("trakt_disconnected")
        !request.ids.hasAnyTraktMappableId() -> ScrobbleDecision.Skip("unmapped_trakt_id")
        request.completesHistoryEntry && request.idempotencyKey in completedSessionKeys -> ScrobbleDecision.Skip("duplicate_completion_already_recorded")
        else -> ScrobbleDecision.SendDirectToTrakt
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
    val title: String? = null,
    val poster: String? = null,
    val stremioUserId: String? = null,
    val stremioOwnerKnown: Boolean = true,
)

data class ExternalTraktReconciliation(
    val authoritativeWatchlist: List<WatchlistItem>,
    val stremioMirrorRemovals: List<StremioLibraryItem>,
    val remainingVelvetMirrorIds: Set<String>,
)

/** Source-of-truth and conflict reconciliation rules for Watchlist sync. */
object WatchlistSyncEngine {
    fun buildTogglePlan(
        item: MetaPreview,
        addToWatchlist: Boolean,
        traktConnected: Boolean,
        existingLibraryItem: StremioLibraryItem?,
        nowEpochMs: Long,
        explicitIds: TraktMediaIds? = null,
    ): WatchlistTogglePlan {
        val ids = explicitIds?.takeIf { it.hasAnyTraktMappableId() } ?: TraktMediaIds.fromContentId(item.id)
        val unmappedForTrakt = traktConnected && !ids.hasAnyTraktMappableId()
        val traktMutation = if (traktConnected && !unmappedForTrakt) TraktWatchlistMutation(addToWatchlist, item.id, item.type, ids, nowEpochMs) else null
        val updatedLibraryItem = existingLibraryItem?.copy(
            name = item.name.ifBlank { existingLibraryItem.name },
            poster = item.poster ?: existingLibraryItem.poster,
            removed = !addToWatchlist,
            temp = !addToWatchlist && existingLibraryItem.state.timeOffsetMs > 0L,
            mtimeEpochMs = maxOf(nowEpochMs, existingLibraryItem.mtimeEpochMs + 1L),
        ) ?: StremioLibraryItem(
            item.id, item.name, item.type, item.poster, item.posterShape,
            removed = !addToWatchlist, temp = false, ctimeEpochMs = nowEpochMs, mtimeEpochMs = nowEpochMs,
        )
        return WatchlistTogglePlan(
            addToWatchlist, traktMutation, unmappedForTrakt, updatedLibraryItem,
            markAsVelvetAddedMirror = addToWatchlist && traktConnected && !unmappedForTrakt && (existingLibraryItem == null || existingLibraryItem.removed),
        )
    }

    fun canonicalizeTraktWatchlist(
        traktRows: List<WatchlistItem>,
        knownLocal: List<WatchlistItem>,
        velvetBookmarkedKeys: Set<WatchlistKey> = emptySet(),
    ): List<WatchlistItem> {
        val result = LinkedHashMap<WatchlistKey, WatchlistItem>()
        for (row in traktRows) {
            val rowType = WatchlistKey.normalizeType(row.type)
            val preferred = knownLocal.filter { it.key.type == rowType && it.ids.hasAnyTraktMappableId() && it.ids.matches(row.ids) }
                .minWithOrNull(compareBy<WatchlistItem>({ it.key !in velvetBookmarkedKeys }, { -it.listedAtEpochMs }, { it.id }))
            val canonicalId = preferred?.id ?: row.ids.canonicalContentId() ?: continue
            val canonical = row.copy(id = canonicalId, type = rowType, source = WatchlistSource.TRAKT)
            result.putIfAbsent(canonical.key, canonical)
        }
        return result.values.toList()
    }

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
            val existing = localLibrary[mirrorId] ?: continue
            val mirrorKey = WatchlistKey.of(existing.type, mirrorId)
            val sentIds = velvetMirrorMatchedIds[mirrorId]
            val stillOnTrakt = mirrorKey in traktKeys ||
                (sentIds != null && sentIds.hasAnyTraktMappableId() && traktWatchlist.any { it.key.type == mirrorKey.type && sentIds.matches(it.ids) })
            if (mirrorKey in protectedKeys || stillOnTrakt) remainingMirrors.add(mirrorId)
            else if (!existing.removed && !existing.hasWatchProgressOrHistory) {
                mirrorRemovals.add(existing.copy(removed = true, temp = false, mtimeEpochMs = maxOf(nowEpochMs, existing.mtimeEpochMs + 1L)))
            }
        }
        return ExternalTraktReconciliation(traktWatchlist.map { it.copy(source = WatchlistSource.TRAKT) }, mirrorRemovals, remainingMirrors)
    }

    fun fallbackWatchlistFromStremioLibrary(libraryItems: Collection<StremioLibraryItem>): List<WatchlistItem> =
        LibrarySyncMerger.activeLibrary(libraryItems).map { item ->
            WatchlistItem(item.id, item.type, item.name, poster = item.poster, ids = TraktMediaIds.fromContentId(item.id), listedAtEpochMs = item.ctimeEpochMs ?: item.mtimeEpochMs, source = WatchlistSource.STREMIO_LIBRARY_FALLBACK)
        }
}
