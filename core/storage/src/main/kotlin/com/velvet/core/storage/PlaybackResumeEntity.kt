package com.velvet.core.storage

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "playback_resume")
data class PlaybackResumeEntity(
    @PrimaryKey
    val contentKey: String,
    val streamSourceJson: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long,
    /** Legacy column kept to avoid a migration; the player no longer writes it (null for new rows). */
    val lastResolvedUrl: String?,
)
