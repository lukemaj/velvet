package com.velvet.core.storage.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "installed_addons")
data class InstalledAddonEntity(
    @PrimaryKey val transportUrl: String,
    val addonId: String,
    val orderIndex: Int,
    val descriptorJson: String,
    val updatedAtMs: Long,
)

@Entity(tableName = "catalog_cache")
data class CatalogCacheEntity(
    @PrimaryKey val cacheKey: String,
    val addonId: String,
    val type: String,
    val catalogId: String,
    val itemsJson: String,
    val fetchedAtMs: Long,
)

@Entity(tableName = "meta_cache")
data class MetaCacheEntity(
    @PrimaryKey val cacheKey: String,
    val type: String,
    val id: String,
    val metaJson: String,
    val fetchedAtMs: Long,
)

@Entity(
    tableName = "library_items",
    indices = [Index(value = ["mtimeEpochMs"]), Index(value = ["removed", "timeOffsetMs"])],
)
data class LibraryItemEntity(
    @PrimaryKey val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val removed: Boolean,
    val temp: Boolean,
    val mtimeEpochMs: Long,
    val lastWatchedEpochMs: Long?,
    val timeOffsetMs: Long,
    val durationMs: Long,
    val timesWatched: Int,
    val velvetAddedMirror: Boolean,
    val itemJson: String,
    val mirrorTraktAccountScope: String? = null,
    val mirrorMatchedIdsJson: String? = null,
)

@Entity(tableName = "watchlist_items")
data class WatchlistItemEntity(
    @PrimaryKey val id: String,
    val type: String,
    val title: String,
    val year: Int?,
    val poster: String?,
    val listedAtEpochMs: Long,
    val source: String,
    val itemJson: String,
)

@Entity(tableName = "personal_lists")
data class PersonalListEntity(
    @PrimaryKey val id: String,
    val slug: String,
    val name: String,
    val description: String?,
    val itemCount: Int,
    val updatedAtEpochMs: Long,
    val enabledOnHome: Boolean,
)

@Entity(
    tableName = "personal_list_items",
    indices = [Index(value = ["listId", "rank"])],
)
data class PersonalListItemEntity(
    @PrimaryKey val compositeKey: String,
    val listId: String,
    val rank: Int,
    val id: String,
    val type: String,
    val title: String,
    val itemJson: String,
)

@Entity(
    tableName = "offline_mutations",
    indices = [
        Index(value = ["accountScope", "mutationType", "dedupeKey"]),
        Index(value = ["createdAtMs"]),
    ],
)
data class OfflineMutationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val accountScope: String,
    val mutationType: String,
    val dedupeKey: String,
    val payloadJson: String,
    val createdAtMs: Long,
    val attemptCount: Int = 0,
    val lastError: String? = null,
)

@Entity(tableName = "completed_scrobbles")
data class CompletedScrobbleEntity(
    @PrimaryKey val idempotencyKey: String,
    val completedAtMs: Long,
)

@Entity(
    tableName = "consumed_trakt_history",
    indices = [Index(value = ["accountScope"])],
)
data class ConsumedTraktHistoryEntity(
    @PrimaryKey val historyKey: String,
    val accountScope: String,
    val playId: String,
    val consumedAtMs: Long,
)

@Entity(
    tableName = "pending_episode_watch_intents",
    indices = [Index(value = ["accountScope", "itemId"])],
)
data class PendingEpisodeWatchIntentEntity(
    @PrimaryKey val compositeKey: String,
    val accountScope: String,
    val itemId: String,
    val itemType: String,
    val itemName: String,
    val videoId: String,
    val watched: Boolean,
    val updatedAtMs: Long,
)

@Entity(tableName = "sync_metadata")
data class SyncMetadataEntity(
    @PrimaryKey val key: String,
    val value: String,
    val updatedAtMs: Long,
)

object OfflineMutationTypes {
    const val STREMIO_LIBRARY_PUT = "STREMIO_LIBRARY_PUT"
    const val STREMIO_LIBRARY_MERGE_PENDING = "STREMIO_LIBRARY_MERGE_PENDING"
    const val TRAKT_SCROBBLE = "TRAKT_SCROBBLE"
    const val TRAKT_WATCHLIST_ADD = "TRAKT_WATCHLIST_ADD"
    const val TRAKT_WATCHLIST_REMOVE = "TRAKT_WATCHLIST_REMOVE"

    val STREMIO_TYPES = listOf(STREMIO_LIBRARY_PUT, STREMIO_LIBRARY_MERGE_PENDING)
    val TRAKT_TYPES = listOf(TRAKT_SCROBBLE, TRAKT_WATCHLIST_ADD, TRAKT_WATCHLIST_REMOVE)
    val TRAKT_WATCHLIST_TYPES = listOf(TRAKT_WATCHLIST_ADD, TRAKT_WATCHLIST_REMOVE)
}
