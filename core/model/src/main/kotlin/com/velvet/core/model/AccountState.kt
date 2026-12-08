package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
data class AccountState(
    val stremioSignedIn: Boolean = false,
    val stremioUser: StremioUser? = null,
    val installedAddonsCount: Int = 0,
    val traktConnected: Boolean = false,
    val traktCredentialsConfigured: Boolean = false,
    val traktDirectScrobbleBlockedByStremioLink: Boolean = false,
    val overrideDirectScrobbleWhenStremioLinked: Boolean = false,
    val pendingOfflineMutationsCount: Int = 0,
    val lastSyncEpochMs: Long? = null,
)
