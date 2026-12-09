package com.velvet.feature.api

data class EpisodeRef(val season: Int, val episode: Int)

/**
 * The episode that follows [current] among the numbers a season really has.
 * Seasons skip numbers and may not start at 1, so nothing is assumed about them.
 */
fun nextInSeason(current: EpisodeRef, episodeNumbers: List<Int>): EpisodeRef? =
    episodeNumbers.filter { it > current.episode }.minOrNull()?.let { current.copy(episode = it) }

/** The season after [current]'s. Specials (season 0) never follow a numbered season. */
fun seasonAfter(current: EpisodeRef, seasons: List<Int>): Int? = seasons.filter { it > current.season && it > 0 }.minOrNull()

/** Where a season starts: its lowest episode number. */
fun firstEpisodeOf(season: Int, episodeNumbers: List<Int>): EpisodeRef? = episodeNumbers.minOrNull()?.let { EpisodeRef(season, it) }

/**
 * Picks the source for the next episode during autoplay: the one in the same
 * binge group as the source just played, so quality and release stay the same.
 * When [originalLanguage] is known, candidates within that binge group are
 * ranked by original-language match before taking the first.
 * Null when the previous source had no group or nothing matches; the caller
 * then lets the viewer choose.
 */
fun autoplaySource(
    previous: SourceOption,
    candidates: List<SourceOption>,
    originalLanguage: String? = null,
): SourceOption? {
    val group = previous.bingeGroup ?: return null
    val matching = candidates.filter { it.bingeGroup == group }
    if (matching.isEmpty()) return null
    if (com.velvet.core.model.tracks.LanguageCodes.normalize(originalLanguage) == null) {
        return matching.first()
    }
    return matching.maxByOrNull { sourceLanguageRank(it, originalLanguage) }
}
