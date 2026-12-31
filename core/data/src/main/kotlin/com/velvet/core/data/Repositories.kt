package com.velvet.core.data

import com.velvet.core.model.AccountState
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonStream
import com.velvet.core.model.CatalogPage
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.MdbListRatings
import com.velvet.core.model.TmdbCastMember
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.PersonalList
import com.velvet.core.model.PersonalListItem
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioQrLinkCode
import com.velvet.core.model.StremioUser
import com.velvet.core.model.SubtitleParseResult
import com.velvet.core.model.SubtitleSelectionResult
import com.velvet.core.model.SubtitleTrackDescriptor
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktDeviceCode
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktRating
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktScrobbleResult
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.core.stremio.AddonStreamBatch
import com.velvet.core.stremio.ServerHealth
import com.velvet.core.stremio.TraktDevicePollResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * One play of one video, bound to the Stremio account session that was current when
 * [LibraryRepository.openPlaySession] returned it. Opaque to callers; obtain a new handle for
 * every play.
 */
class PlaySessionHandle internal constructor(
    internal val id: Long,
    internal val accountSessionGeneration: Long,
    val item: MetaPreview,
    /** The play's video: the movie id for a movie, the episode id for a series. */
    val videoId: String,
    val isNewPlay: Boolean,
) {
    override fun toString(): String = "PlaySessionHandle(id=$id, isNewPlay=$isNewPlay)"
}

/**
 * A credential change could not be persisted to disk. Nothing changed: the previous account
 * session stays active in memory and after a restart, so the UI can report the failure and retry.
 */
class CredentialsNotPersistedException(val operation: String) :
    IllegalStateException("credentials_not_persisted:$operation")

data class LibrarySyncOutcome(
    val syncedRemoteCount: Int,
)

/**
 * Explicit outcome of an online-only Stremio library write so Milestone 3 UI can surface
 * "Not saved, no connection" without mutating local library state on offline failures.
 *
 * - [Saved]: remote and local state committed completely.
 * - [SavedWithoutEpisodeBitfield]: playback progress/completion (`timeOffset`, `flaggedWatched`,
 *   `timesWatched`) was saved, but the series `watchedBitfield` could not be updated on episode
 *   completion (e.g. `"meta_unreachable"`, `"episode_order_unavailable"`, or `"episode_order_changed"`).
 * - [Throttled]: progress tick accumulated in memory within the push interval.
 * - [Offline]: network/remote failure; local Room state unchanged.
 * - [SessionChanged]: active Stremio account session changed before or during the write.
 * - [PlaySessionClosed]: the play handle was already finished or superseded by a newer play.
 * - [NotSaved]: write refused without mutating local state.
 */
sealed interface LibraryWriteResult {
    data object Saved : LibraryWriteResult
    data class SavedWithoutEpisodeBitfield(val reason: String) : LibraryWriteResult
    data object Throttled : LibraryWriteResult
    data object Offline : LibraryWriteResult
    data object SessionChanged : LibraryWriteResult
    data object PlaySessionClosed : LibraryWriteResult
    data class NotSaved(val reason: String) : LibraryWriteResult
}

/**
 * Canonical episode ordering used when reading and writing Stremio watched bitfields:
 * by season, then episode, then release date.
 */
fun episodeWatchedOrder(videos: List<VideoEpisode>): List<String> =
    videos
        .sortedWith(
            compareBy<VideoEpisode>(
                { it.season ?: Int.MIN_VALUE },
                { it.episode ?: Int.MIN_VALUE },
                { it.releasedIso ?: "" },
            ),
        )
        .map { it.id }

data class WatchlistSyncOutcome(
    val itemCount: Int,
    val personalListsCount: Int,
    val skippedUnchangedByLastActivities: Boolean = false,
    val stremioMirrorsRemoved: Int = 0,
)

/**
 * Explicit outcome of a watchlist toggle:
 * - [Synced]: acknowledged on the active authority (Trakt when connected, Stremio when disconnected).
 * - [QueuedOffline]: returned ONLY when a durable Trakt offline mutation row was enqueued in Room.
 * - [Offline]: online-only Stremio watchlist write failed (nothing queued; Room unchanged).
 * - [SessionChanged]: active Stremio or Trakt account changed mid-operation.
 * - [NotSaved]: operation refused without mutating local state (e.g. unreadable credentials).
 */
sealed interface WatchlistToggleResult {
    data object Synced : WatchlistToggleResult
    data object QueuedOffline : WatchlistToggleResult
    data object Offline : WatchlistToggleResult
    data object SessionChanged : WatchlistToggleResult
    data class NotSaved(val reason: String) : WatchlistToggleResult
    data class UnmappedForTrakt(val itemId: String) : WatchlistToggleResult
    data class UnmatchedOnTrakt(val itemId: String) : WatchlistToggleResult

    /**
     * Stremio saved, but Trakt refused the change for good (`reason` is `"account_limit"` for
     * HTTP 420 or `"http_<code>"`); the intent was dropped and the local watchlist row rolled back.
     */
    data class RejectedByTrakt(val itemId: String, val reason: String) : WatchlistToggleResult
}

data class OfflineQueueFlushResult(
    val succeeded: Int,
    val failed: Int,
    val droppedAsStale: Int,
    val skippedByGuard: Int,
    val alreadyHandled: Int = 0,
    /** Trakt watchlist intents Trakt refused for good; dropped without blocking later intents. */
    val rejected: Int = 0,
)

sealed interface ScrobbleExecutionResult {
    data class Sent(val result: TraktScrobbleResult) : ScrobbleExecutionResult
    data class Skipped(val reason: String) : ScrobbleExecutionResult
    data class QueuedOffline(val idempotencyKey: String) : ScrobbleExecutionResult
}

interface CatalogRepository {
    /** Every catalog the installed addons declare, in installed order. */
    fun observeCatalogs(): Flow<List<CatalogRef>>
    suspend fun loadCatalogPage(
        ref: CatalogRef,
        extra: Map<String, String> = emptyMap(),
        forceRefresh: Boolean = false,
    ): CatalogPage
}

/** The catalogs that can have a row of their own: all but those that only answer a search. */
fun CatalogRepository.observeHomeCatalogs(): Flow<List<CatalogRef>> =
    observeCatalogs().map { refs -> refs.filterNot { "search" in it.requiredExtras } }

data class MetaUpdate(
    val accountUserId: String?,
    val item: MetaItem,
    val authoritativeRefresh: Boolean = false,
)

interface MetaRepository {
    /**
     * Returns the title's metadata. A cached title that has expired or still awaits its language is returned
     * at once and refreshed in the background; [observeMetaUpdates] then carries what changed.
     */
    suspend fun getMeta(
        type: String,
        id: String,
        forceRefresh: Boolean = false,
    ): MetaItem?

    /**
     * Emits session-scoped [MetaUpdate] values for an already-returned title in the active session:
     * when late-arriving metadata (such as a slower lower-priority addon response) adds explicit
     * original language or changes country evidence, when a slower higher-priority addon supplies better
     * content, and when the background refresh of an expired cached title found something new.
     */
    fun observeMetaUpdates(): Flow<MetaUpdate> = kotlinx.coroutines.flow.emptyFlow()

    /**
     * Fetches the Trakt community rating for ([type], [id]) and caches it on the stored
     * [MetaItem] row in Room (~24 h). Returns null with no network call when no Trakt client ID is
     * configured or [id] is not an IMDb ID.
     */
    suspend fun getTraktRating(
        type: String,
        id: String,
    ): TraktRating? = null

    /**
     * Fetches Rotten Tomatoes (Tomatometer + Popcornmeter), IMDb, and Metacritic scores from
     * MDBList for ([type], [id]) and caches them on the stored [MetaItem] row in Room (~24 h).
     * Returns null with no network call when no MDBList API key is configured or [id] is not an
     * IMDb ID.
     */
    suspend fun getMdbListRatings(
        type: String,
        id: String,
    ): MdbListRatings? = null

    /**
     * Fetches the TMDB cast for ([type], [id]) with the viewer's own TMDB key; for a series episode
     * ([season], [episode]) the episode's credits including guest stars. Returns null with no network
     * call when no TMDB key is saved, and null when TMDB does not know the title or the call fails.
     */
    suspend fun getTmdbCast(
        type: String,
        id: String,
        season: Int?,
        episode: Int?,
    ): List<TmdbCastMember>? = null
}

interface StreamRepository {
    suspend fun getStreams(
        type: String,
        id: String,
    ): AddonFanOutResult<AddonStream>

    /**
     * Emits everything found so far, in installed-addon order, each time an addon answers with streams, so
     * a slow addon never holds back a fast one. Ends with exactly one complete batch, which is empty when
     * the account session changed on the way.
     */
    fun observeStreams(type: String, id: String): Flow<AddonStreamBatch> =
        flow { emit(AddonStreamBatch(getStreams(type, id), complete = true)) }

    suspend fun resolveStreamUrl(
        source: StreamSource,
        serverConfig: RemoteServerConfig? = null,
    ): String
}

interface LibraryRepository {
    fun observeLibrary(): Flow<List<StremioLibraryItem>>
    fun observeContinueWatching(): Flow<List<StremioLibraryItem>>
    fun observeItem(id: String): Flow<StremioLibraryItem?>
    suspend fun syncWithRemote(): LibrarySyncOutcome
    /**
     * Opens one play of one video and binds it to the current Stremio account session.
     *
     * Player contract:
     * - Call once per play (fresh play, rewatch, or resume) and pass the returned handle to every
     *   [recordPlaybackProgress] and the final [finishPlaybackSession] of that play.
     * - Pass `isNewPlay = true` for a fresh play or rewatch so prior play state (`timeWatched`,
     *   `flaggedWatched`, `timeOffset`) resets at the play's first successful write; pass `false`
     *   to resume.
     * - [videoId] is required: `item.id` for a movie, the episode id for a series (a series play
     *   with `videoId == item.id` is refused with [IllegalArgumentException]). Switching episode
     *   means opening a new handle.
     * - Opening a handle supersedes any earlier handle for the same `item.id`.
     * - A handle opened before a sign-out or account switch is dead: its writes return
     *   [LibraryWriteResult.SessionChanged] with no network call, and any metadata fetch or cache
     *   write it started commits only while that account session is unchanged.
     */
    suspend fun openPlaySession(
        item: MetaPreview,
        videoId: String,
        isNewPlay: Boolean = false,
    ): PlaySessionHandle
    /**
     * Records live playback progress for the play behind [handle].
     *
     * - Pass `isSeek = true` on EVERY user seek (especially backward jumps/rewinds): a backward
     *   position jump without `isSeek = true` keeps the previous higher `timeOffsetMs` resume
     *   offset to preserve monotonic progress across normal ticks and unload.
     * - Returns [LibraryWriteResult.PlaySessionClosed] for a finished or superseded handle,
     *   without a network call.
     */
    suspend fun recordPlaybackProgress(
        handle: PlaySessionHandle,
        positionMs: Long,
        durationMs: Long,
        isSeek: Boolean = false,
    ): LibraryWriteResult
    /**
     * Finalizes the play behind [handle] on player unload/stop. Idempotent: once a finish commits,
     * later finishes on the same handle return [LibraryWriteResult.Saved] without a network call.
     */
    suspend fun finishPlaybackSession(
        handle: PlaySessionHandle,
        positionMs: Long,
        durationMs: Long,
    ): LibraryWriteResult
    suspend fun markWatched(
        item: MetaPreview,
        watched: Boolean,
        videoId: String? = null,
    ): LibraryWriteResult
    suspend fun markEpisodeWatched(
        item: MetaPreview,
        videoId: String,
        orderedVideoIds: List<String> = emptyList(),
        watched: Boolean,
    ): LibraryWriteResult
    /** Removes ([type], [itemId]) from the library; a same-id row of another type returns `NotSaved("type_conflict")`. */
    suspend fun removeFromLibrary(type: String, itemId: String): LibraryWriteResult
}

interface WatchlistRepository {
    fun observeWatchlist(): Flow<List<WatchlistItem>>
    /** Exact membership of ([type], [id]); `show` and `series` are the same type. No id aliases. */
    fun observeIsOnWatchlist(type: String, id: String): Flow<Boolean>
    fun observePersonalLists(): Flow<List<PersonalList>>
    fun observeHomePersonalLists(): Flow<List<PersonalList>>
    fun observePersonalListItems(listId: String): Flow<List<PersonalListItem>>
    suspend fun toggleWatchlist(
        item: MetaPreview,
        add: Boolean,
        explicitIds: TraktMediaIds? = null,
    ): WatchlistToggleResult
    suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean)
    suspend fun syncWatchlistAndLists(forceRefresh: Boolean = false): WatchlistSyncOutcome
}

interface SearchRepository {
    suspend fun search(
        query: String,
        typeFilter: String? = null,
    ): AddonFanOutResult<MetaPreview>

    /** Each time a catalog answers, emits everything found so far in installed-catalog order, so a slow addon never holds back a fast one. */
    fun observeSearch(query: String, typeFilter: String? = null): Flow<List<MetaPreview>> =
        flow { search(query, typeFilter).items.takeIf { it.isNotEmpty() }?.let { emit(it) } }
}

interface SubtitleRepository {
    suspend fun getSubtitles(
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
    ): AddonFanOutResult<ExternalSubtitle>

    /**
     * Queries subtitle addons concurrently and emits each addon's subtitles as they arrive so a
     * slow or failing addon never discards a faster addon's tracks.
     */
    fun observeSubtitles(
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
        perAddonTimeoutMs: Long? = null,
    ): Flow<List<ExternalSubtitle>> = kotlinx.coroutines.flow.flow {
        val items = getSubtitles(type, id, extra).items
        if (items.isNotEmpty()) emit(items)
    }

    suspend fun loadExternalSubtitle(subtitle: ExternalSubtitle): SubtitleParseResult

    fun selectSubtitleTrack(
        availableTracks: List<SubtitleTrackDescriptor>,
        subtitlesEnabledByUser: Boolean,
        preferredSubtitleLanguage: String?,
        activeAudioLanguage: String?,
        preferredAudioLanguage: String?,
    ): SubtitleSelectionResult
}

interface TraktScrobbleRepository {
    suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult
}

interface AccountRepository {
    fun observeAccountState(): Flow<AccountState>
    fun observeInstalledAddons(): Flow<List<AddonDescriptor>>
    suspend fun startStremioQrLogin(): StremioQrLinkCode
    suspend fun pollStremioQrLogin(code: String): Boolean
    suspend fun signInStremioWithPassword(email: String, password: String): StremioUser
    /** Throws [CredentialsNotPersistedException] (signed-in state unchanged) when the sign-out cannot be persisted. */
    suspend fun signOutStremio()
    suspend fun refreshAddons(): List<AddonDescriptor>
    suspend fun configureTraktCredentials(credentials: TraktClientCredentials)
    suspend fun startTraktDeviceAuth(): TraktDeviceCode
    suspend fun pollTraktDeviceAuth(deviceCode: String): TraktDevicePollResult
    /** Throws [CredentialsNotPersistedException] (still connected) when the token removal cannot be persisted. */
    suspend fun disconnectTrakt()
    /** Saves the viewer's own TMDB key, trimmed. Throws [IllegalArgumentException] for a blank key and keeps the saved one. */
    suspend fun setTmdbApiKey(key: String)
    /** Removes the saved TMDB key; cast falls back to addon names. */
    suspend fun clearTmdbApiKey()
    suspend fun getRemoteServerConfig(): RemoteServerConfig?
    suspend fun setRemoteServerConfig(config: RemoteServerConfig)
    suspend fun probeRemoteServer(config: RemoteServerConfig): ServerHealth
    suspend fun flushOfflineQueue(): OfflineQueueFlushResult
}

/**
 * Aggregated data facade for Milestone 3 UI screens and ViewModels.
 */
interface VelvetDataClient {
    val catalogs: CatalogRepository
    val meta: MetaRepository
    val streams: StreamRepository
    val library: LibraryRepository
    val watchlist: WatchlistRepository
    val search: SearchRepository
    val subtitles: SubtitleRepository
    val scrobble: TraktScrobbleRepository
    val account: AccountRepository
}
