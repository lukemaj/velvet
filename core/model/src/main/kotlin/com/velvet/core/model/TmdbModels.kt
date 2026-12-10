package com.velvet.core.model

/**
 * One credited person from TMDB. [guest] marks an episode guest star. [profilePath] is TMDB's
 * relative image path (for example `/abc.jpg`), or null when TMDB has no photo.
 */
data class TmdbCastMember(
    val name: String,
    val character: String? = null,
    val profilePath: String? = null,
    val guest: Boolean = false,
)
