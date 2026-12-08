package com.velvet.feature.api

data class EpisodeRef(val season: Int, val episode: Int)

/** The episode after [current], crossing into the next season when one exists. */
fun nextEpisode(
    current: EpisodeRef,
    episodesInSeason: Int,
    seasons: List<Int>,
): EpisodeRef? {
    if (current.episode < episodesInSeason) return current.copy(episode = current.episode + 1)
    val next = seasons.sorted().firstOrNull { it > current.season } ?: return null
    return EpisodeRef(next, 1)
}

/**
 * Picks the source for the next episode during autoplay: the one in the same
 * binge group as the source just played, so quality and release stay the same.
 * Null when the previous source had no group or nothing matches; the caller
 * then lets the viewer choose.
 */
fun autoplaySource(previous: SourceOption, candidates: List<SourceOption>): SourceOption? {
    val group = previous.bingeGroup ?: return null
    return candidates.firstOrNull { it.bingeGroup == group }
}
