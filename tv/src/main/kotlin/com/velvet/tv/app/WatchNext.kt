package com.velvet.tv.app

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.TitleKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A deep link to playback: velvet://play/<title>?s=<season>&e=<episode>. */
data class PlayLink(val titleId: String, val season: Int?, val episode: Int?) {
    fun toUri(): Uri = Uri.Builder().scheme("velvet").authority("play").appendPath(titleId).apply {
        if (season != null) appendQueryParameter("s", season.toString())
        if (episode != null) appendQueryParameter("e", episode.toString())
    }.build()

    companion object {
        fun parse(uri: Uri): PlayLink? {
            if (uri.scheme != "velvet" || uri.host != "play") return null
            val id = uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
            return PlayLink(id, uri.getQueryParameter("s")?.toIntOrNull(), uri.getQueryParameter("e")?.toIntOrNull())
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
)

/** Position and duration follow from what is left and how far along the title is. */
fun watchNextCard(item: ContinueItem): WatchNextCard {
    val p = item.progress
    val remainingMs = p.remainingMinutes * 60_000L
    val fraction = p.fraction.coerceIn(0f, 0.99f)
    val durationMs = (remainingMs / (1f - fraction)).toLong()
    return WatchNextCard(
        key = item.title.id,
        title = item.title.name,
        description = item.title.synopsis,
        isEpisode = item.title.kind == TitleKind.Series,
        season = p.season,
        episode = p.episode,
        positionMs = durationMs - remainingMs,
        durationMs = durationMs,
        // The launcher loads artwork itself, so only web artwork can be handed over.
        posterUrl = item.title.landscape.takeIf { it.startsWith("http://") || it.startsWith("https://") },
        link = PlayLink(item.title.id, p.season, p.episode),
    )
}

/**
 * Keeps the launcher's Watch Next row equal to Continue Watching: new titles
 * are added, progress is updated, and anything no longer in the list
 * (finished or removed) is taken off.
 */
class WatchNextPublisher(private val context: Context) {
    suspend fun sync(items: List<ContinueItem>): Unit = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val existing = HashMap<String, Long>()
        runCatching {
            resolver.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, WatchNextProgram.PROJECTION, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val program = WatchNextProgram.fromCursor(c)
                    program.internalProviderId?.let { existing[it] = program.id }
                }
            }
        }
        val now = System.currentTimeMillis()
        items.map(::watchNextCard).forEachIndexed { order, card ->
            val values = WatchNextProgram.Builder()
                .setType(if (card.isEpisode) TvContractCompat.WatchNextPrograms.TYPE_TV_EPISODE else TvContractCompat.WatchNextPrograms.TYPE_MOVIE)
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                // Earlier items in the list count as watched more recently.
                .setLastEngagementTimeUtcMillis(now - order * 1_000L)
                .setTitle(card.title)
                .setDescription(card.description)
                .setLastPlaybackPositionMillis(card.positionMs.toInt())
                .setDurationMillis(card.durationMs.toInt())
                .setInternalProviderId(card.key)
                .setIntent(Intent(Intent.ACTION_VIEW, card.link.toUri()).setPackage(context.packageName))
                .apply {
                    card.season?.let { setSeasonNumber(it) }
                    card.episode?.let { setEpisodeNumber(it) }
                    card.posterUrl?.let { setPosterArtUri(Uri.parse(it)) }
                }
                .build()
                .toContentValues()
            runCatching {
                val id = existing.remove(card.key)
                if (id != null) {
                    resolver.update(ContentUris.withAppendedId(TvContractCompat.WatchNextPrograms.CONTENT_URI, id), values, null, null)
                } else {
                    resolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, values)
                }
            }
        }
        existing.values.forEach { id ->
            runCatching { resolver.delete(ContentUris.withAppendedId(TvContractCompat.WatchNextPrograms.CONTENT_URI, id), null, null) }
        }
    }
}
