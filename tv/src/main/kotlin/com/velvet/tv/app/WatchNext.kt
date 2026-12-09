package com.velvet.tv.app

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.BaseColumns
import android.util.Log
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.TitleKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A deep link to playback: velvet://play/<title>?s=<season>&e=<episode>, or
 * ?v=<video id> for an episode whose id does not spell out season and episode.
 */
data class PlayLink(val titleId: String, val season: Int?, val episode: Int?, val videoId: String? = null) {
    fun toUri(): Uri = Uri.Builder().scheme("velvet").authority("play").appendPath(titleId).apply {
        if (season != null) appendQueryParameter("s", season.toString())
        if (episode != null) appendQueryParameter("e", episode.toString())
        if (videoId != null) appendQueryParameter("v", videoId)
    }.build()

    companion object {
        fun parse(uri: Uri): PlayLink? {
            if (uri.scheme != "velvet" || uri.host != "play") return null
            val id = uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
            return PlayLink(id, uri.getQueryParameter("s")?.toIntOrNull(), uri.getQueryParameter("e")?.toIntOrNull(), uri.getQueryParameter("v")?.takeIf { it.isNotBlank() })
        }
    }
}

/** One Watch Next card, before it becomes a provider row. */
data class WatchNextCard(
    val key: String,
    val title: String,
    val description: String,
    val isEpisode: Boolean,
    val season: Int?,
    val episode: Int?,
    val positionMs: Long,
    val durationMs: Long,
    val posterUrl: String?,
    val link: PlayLink,
    /** When the title was last played. The launcher orders the row by it. */
    val lastWatchedEpochMs: Long?,
)

/**
 * Uses the exact saved position and duration when the data layer supplied them,
 * falling back to remaining minutes and fraction otherwise. A title whose length
 * is not known still gets its card, with the place it resumes and a duration of
 * zero: no length is made up for it.
 */
fun watchNextCard(item: ContinueItem): WatchNextCard {
    val p = item.progress
    val left = p.remainingMinutes
    val remainingMs = (left ?: 0) * 60_000L
    val fraction = p.fraction.coerceIn(0f, 0.99f)
    val durationMs = p.durationMs?.takeIf { it > 0L }
        ?: if (left == null) 0L else (remainingMs / (1f - fraction)).toLong()
    val positionMs = p.positionMs
        ?: if (left == null) 0L else durationMs - remainingMs
    return WatchNextCard(
        key = item.title.id,
        title = item.title.name,
        description = item.title.synopsis,
        isEpisode = item.title.kind == TitleKind.Series,
        season = p.season,
        episode = p.episode,
        positionMs = positionMs,
        durationMs = durationMs,
        // The launcher loads artwork itself, so only web artwork can be handed over.
        posterUrl = item.title.landscape?.takeIf { it.startsWith("http://") || it.startsWith("https://") },
        // An episode known only by its id keeps that id, so the link can still find it.
        link = PlayLink(item.title.id, p.season, p.episode, p.videoId.takeIf { p.season == null || p.episode == null }),
        lastWatchedEpochMs = p.lastWatchedEpochMs,
    )
}

/**
 * Keeps the launcher's Watch Next row equal to Continue Watching: new titles
 * are added, progress is updated, and anything no longer in the list
 * (finished or removed) is taken off.
 */
/** What one sync changed on the launcher, and how many writes the provider refused. */
data class WatchNextResult(val added: Int, val updated: Int, val removed: Int, val failed: Int)

class WatchNextPublisher(private val context: Context) {
    // One change to the launcher's row at a time: a wipe never runs through the middle of a sync.
    private val oneAtATime = Mutex()

    /**
     * Takes every card of this app off the launcher. True only when the launcher
     * was seen to hold none afterwards. A refused delete, a delete the provider
     * answers with a negative count (it does when the call to it failed), a row
     * still there, or a table that cannot be read to check: all are false, so
     * the caller knows cards may be left.
     */
    suspend fun clear(): Boolean = oneAtATime.withLock {
        withContext(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val watchNext = TvContractCompat.WatchNextPrograms.CONTENT_URI
                if (resolver.delete(watchNext, null, null) < 0) return@withContext false
                val left = resolver.query(watchNext, arrayOf(BaseColumns._ID), null, null, null)?.use { it.count }
                left == 0
            } catch (e: RuntimeException) {
                Log.w(TAG, "watch next clear failed: ${e.javaClass.simpleName}")
                false
            }
        }
    }

    suspend fun sync(items: List<ContinueItem>): WatchNextResult = oneAtATime.withLock { reconcile(items) }

    private suspend fun reconcile(items: List<ContinueItem>): WatchNextResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val watchNext = TvContractCompat.WatchNextPrograms.CONTENT_URI
        var added = 0
        var updated = 0
        var removed = 0
        var failed = 0
        fun attempt(what: String, write: () -> Boolean): Boolean = try {
            write().also { if (!it) failed++ }
        } catch (e: RuntimeException) {
            // SecurityException or a provider that is absent on this device. No titles in logs.
            Log.w(TAG, "watch next $what failed: ${e.javaClass.simpleName}")
            failed++
            false
        }

        if (items.isEmpty()) {
            // Nothing may stay: an account left, or nothing is in progress. One delete of all of
            // this app's rows needs no reading first, so it works even when reading fails, and
            // it takes repeated rows of one title with it.
            attempt("clear") {
                removed = resolver.delete(watchNext, null, null)
                true
            }
            return@withContext finish(added, updated, removed, failed)
        }

        // Every row this app has on the launcher, by title. One title may have more than one
        // row after an earlier sync that could not read the table.
        val existing = HashMap<String, MutableList<Long>>()
        val read = attempt("query") {
            val cursor = resolver.query(watchNext, WatchNextProgram.PROJECTION, null, null, null) ?: return@attempt false
            cursor.use { c ->
                while (c.moveToNext()) {
                    val program = WatchNextProgram.fromCursor(c)
                    program.internalProviderId?.let { existing.getOrPut(it) { ArrayList() } += program.id }
                }
            }
            true
        }
        // Without knowing what is there, adding would repeat titles and nothing could be
        // taken off. Leave the row as it is; the next sync tries again.
        if (!read) return@withContext finish(added, updated, removed, failed)
        val now = System.currentTimeMillis()
        items.map(::watchNextCard).forEachIndexed { order, card ->
            val values = WatchNextProgram.Builder()
                .setType(if (card.isEpisode) TvContractCompat.WatchNextPrograms.TYPE_TV_EPISODE else TvContractCompat.WatchNextPrograms.TYPE_MOVIE)
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                // The real last-watched time, so a sync never reorders the launcher's row.
                // Without one, list order stands in: earlier items count as more recent.
                .setLastEngagementTimeUtcMillis(card.lastWatchedEpochMs ?: (now - order * 1_000L))
                .setTitle(card.title)
                .setDescription(card.description)
                .setLastPlaybackPositionMillis(card.positionMs.toInt())
                .setDurationMillis(card.durationMs.toInt())
                .setInternalProviderId(card.key)
                .setIntent(Intent(Intent.ACTION_VIEW, card.link.toUri()).setPackage(context.packageName))
                .apply {
                    card.season?.let { setSeasonNumber(it) }
                    card.episode?.let { setEpisodeNumber(it) }
                    card.posterUrl?.let {
                        // Wide artwork, shown uncropped.
                        setPosterArtUri(Uri.parse(it))
                        setPosterArtAspectRatio(TvContractCompat.WatchNextPrograms.ASPECT_RATIO_16_9)
                    }
                }
                .build()
                .toContentValues()
            val ids = existing.remove(card.key).orEmpty()
            if (ids.isNotEmpty()) {
                if (attempt("update") { resolver.update(ContentUris.withAppendedId(watchNext, ids.first()), values, null, null) > 0 }) updated++
                // One row per title: any others are repeats.
                ids.drop(1).forEach { id -> if (attempt("delete") { resolver.delete(ContentUris.withAppendedId(watchNext, id), null, null) > 0 }) removed++ }
            } else {
                if (attempt("insert") { resolver.insert(watchNext, values) != null }) added++
            }
        }
        existing.values.flatten().forEach { id ->
            if (attempt("delete") { resolver.delete(ContentUris.withAppendedId(watchNext, id), null, null) > 0 }) removed++
        }
        finish(added, updated, removed, failed)
    }

    private fun finish(added: Int, updated: Int, removed: Int, failed: Int) = WatchNextResult(added, updated, removed, failed).also {
        Log.i(TAG, "watch next sync: added=${it.added} updated=${it.updated} removed=${it.removed} failed=${it.failed}")
    }

    private companion object {
        const val TAG = "VelvetWatchNext"
    }
}
