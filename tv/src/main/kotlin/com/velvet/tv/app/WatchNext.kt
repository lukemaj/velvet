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

data class PlayLink(val titleId: String, val season: Int?, val episode: Int?, val videoId: String? = null) {
    fun toUri(): Uri = Uri.Builder().scheme("velvet").authority("play").appendPath(titleId).apply {
        season?.let { appendQueryParameter("s", it.toString()) }
        episode?.let { appendQueryParameter("e", it.toString()) }
        videoId?.let { appendQueryParameter("v", it) }
    }.build()

    companion object {
        fun parse(uri: Uri): PlayLink? {
            if (uri.scheme != "velvet" || uri.host != "play") return null
            val id = uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
            return PlayLink(id, uri.getQueryParameter("s")?.toIntOrNull(), uri.getQueryParameter("e")?.toIntOrNull(), uri.getQueryParameter("v")?.takeIf { it.isNotBlank() })
        }
    }
}

data class WatchNextCard(
    val key: String, val title: String, val description: String, val isEpisode: Boolean,
    val season: Int?, val episode: Int?, val positionMs: Long, val durationMs: Long,
    val posterUrl: String?, val link: PlayLink, val lastWatchedEpochMs: Long?,
)

fun watchNextCard(item: ContinueItem): WatchNextCard {
    val p = item.progress
    val left = p.remainingMinutes
    val remainingMs = (left ?: 0) * 60_000L
    val fraction = p.fraction.coerceIn(0f, 0.99f)
    val durationMs = p.durationMs?.takeIf { it > 0L } ?: if (left == null) 0L else (remainingMs / (1f - fraction)).toLong()
    val positionMs = p.positionMs ?: if (left == null) 0L else durationMs - remainingMs
    return WatchNextCard(
        key = item.title.id, title = item.title.name, description = item.title.synopsis,
        isEpisode = item.title.kind == TitleKind.Series, season = p.season, episode = p.episode,
        positionMs = positionMs, durationMs = durationMs,
        posterUrl = item.title.landscape?.takeIf { it.startsWith("http://") || it.startsWith("https://") },
        link = PlayLink(item.title.id, p.season, p.episode, p.videoId.takeIf { p.season == null || p.episode == null }),
        lastWatchedEpochMs = p.lastWatchedEpochMs,
    )
}

data class WatchNextResult(val added: Int, val updated: Int, val removed: Int, val failed: Int)

class WatchNextPublisher(private val context: Context) {
    private val oneAtATime = Mutex()

    suspend fun clear(): Boolean = oneAtATime.withLock {
        withContext(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val uri = TvContractCompat.WatchNextPrograms.CONTENT_URI
                if (resolver.delete(uri, null, null) < 0) return@withContext false
                resolver.query(uri, arrayOf(BaseColumns._ID), null, null, null)?.use { it.count } == 0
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
        var added = 0; var updated = 0; var removed = 0; var failed = 0
        fun attempt(what: String, write: () -> Boolean): Boolean = try {
            write().also { if (!it) failed++ }
        } catch (e: RuntimeException) {
            Log.w(TAG, "watch next $what failed: ${e.javaClass.simpleName}")
            failed++; false
        }

        if (items.isEmpty()) {
            attempt("clear") { removed = resolver.delete(watchNext, null, null); true }
            return@withContext finish(added, updated, removed, failed)
        }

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
        if (!read) return@withContext finish(added, updated, removed, failed)
        val now = System.currentTimeMillis()
        items.map(::watchNextCard).forEachIndexed { order, card ->
            val values = WatchNextProgram.Builder()
                .setType(if (card.isEpisode) TvContractCompat.WatchNextPrograms.TYPE_TV_EPISODE else TvContractCompat.WatchNextPrograms.TYPE_MOVIE)
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                .setLastEngagementTimeUtcMillis(card.lastWatchedEpochMs ?: (now - order * 1_000L))
                .setTitle(card.title).setDescription(card.description)
                .setLastPlaybackPositionMillis(card.positionMs.toInt()).setDurationMillis(card.durationMs.toInt())
                .setInternalProviderId(card.key)
                .setIntent(Intent(Intent.ACTION_VIEW, card.link.toUri()).setPackage(context.packageName))
                .apply {
                    card.season?.let(::setSeasonNumber)
                    card.episode?.let(::setEpisodeNumber)
                    card.posterUrl?.let { setPosterArtUri(Uri.parse(it)); setPosterArtAspectRatio(TvContractCompat.WatchNextPrograms.ASPECT_RATIO_16_9) }
                }
                .build().toContentValues()
            val ids = existing.remove(card.key).orEmpty()
            if (ids.isNotEmpty()) {
                if (attempt("update") { resolver.update(ContentUris.withAppendedId(watchNext, ids.first()), values, null, null) > 0 }) updated++
                ids.drop(1).forEach { id -> if (attempt("delete") { resolver.delete(ContentUris.withAppendedId(watchNext, id), null, null) > 0 }) removed++ }
            } else if (attempt("insert") { resolver.insert(watchNext, values) != null }) {
                added++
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

    private companion object { const val TAG = "VelvetWatchNext" }
}
