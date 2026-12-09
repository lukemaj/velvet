package com.velvet.core.storage.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.AudioRole
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.tracks.TitleTrackMemory

/**
 * The audio and subtitle choice the viewer last made by hand for one title (series or movie),
 * keyed by its Stremio meta id. The audio columns hold an [AudioMemory] when [audioOrdinal] is set.
 * [subtitleState] is null when no subtitle choice was made, [SUBTITLE_OFF] or [SUBTITLE_TRACK]; the
 * subtitle columns describe the track only for [SUBTITLE_TRACK].
 */
@Entity(tableName = "title_track_memory")
data class TitleTrackMemoryEntity(
    @PrimaryKey val titleId: String,
    val audioLanguage: String?,
    val audioCodec: String?,
    val audioChannels: Int?,
    val audioLabel: String?,
    val audioRole: String?,
    val audioOrdinal: Int?,
    val subtitleState: String?,
    val subtitleLanguage: String?,
    val subtitleForced: Boolean,
    val subtitleHearingImpaired: Boolean,
    val subtitleLabel: String?,
    val subtitleExternal: Boolean,
    val subtitleCommentary: Boolean,
    val subtitleOrdinal: Int,
    val subtitleExternalIdentity: String? = null,
    val updatedAtMs: Long,
) {
    companion object {
        const val SUBTITLE_OFF = "off"
        const val SUBTITLE_TRACK = "track"
    }
}

@Dao
abstract class TitleTrackMemoryDao {
    @Query("SELECT * FROM title_track_memory WHERE titleId = :titleId LIMIT 1")
    abstract suspend fun get(titleId: String): TitleTrackMemoryEntity?

    @Query(
        "INSERT OR IGNORE INTO title_track_memory " +
            "(titleId, subtitleForced, subtitleHearingImpaired, subtitleExternal, subtitleCommentary, " +
            "subtitleOrdinal, updatedAtMs) VALUES (:titleId, 0, 0, 0, 0, -1, :nowMs)",
    )
    protected abstract suspend fun ensureRow(titleId: String, nowMs: Long)

    @Query(
        "UPDATE title_track_memory SET audioLanguage = :language, audioCodec = :codec, " +
            "audioChannels = :channels, audioLabel = :label, audioRole = :role, " +
            "audioOrdinal = :ordinal, updatedAtMs = :nowMs WHERE titleId = :titleId",
    )
    protected abstract suspend fun updateAudio(
        titleId: String,
        language: String?,
        codec: String?,
        channels: Int,
        label: String?,
        role: String,
        ordinal: Int,
        nowMs: Long,
    )

    @Query(
        "UPDATE title_track_memory SET subtitleState = :state, subtitleLanguage = :language, " +
            "subtitleForced = :forced, subtitleHearingImpaired = :hearingImpaired, subtitleLabel = :label, " +
            "subtitleExternal = :external, subtitleCommentary = :commentary, subtitleOrdinal = :ordinal, " +
            "subtitleExternalIdentity = :externalIdentity, updatedAtMs = :nowMs WHERE titleId = :titleId",
    )
    protected abstract suspend fun updateSubtitle(
        titleId: String,
        state: String,
        language: String?,
        forced: Boolean,
        hearingImpaired: Boolean,
        label: String?,
        external: Boolean,
        commentary: Boolean,
        ordinal: Int,
        externalIdentity: String?,
        nowMs: Long,
    )

    @Transaction
    open suspend fun setAudio(titleId: String, memory: AudioMemory, nowMs: Long) {
        ensureRow(titleId, nowMs)
        updateAudio(
            titleId, memory.language, memory.codec, memory.channelCount, memory.label, memory.role.name,
            memory.ordinal, nowMs,
        )
    }

    @Transaction
    open suspend fun setSubtitle(
        titleId: String,
        state: String,
        language: String?,
        forced: Boolean,
        hearingImpaired: Boolean,
        label: String?,
        external: Boolean,
        commentary: Boolean,
        ordinal: Int,
        externalIdentity: String?,
        nowMs: Long,
    ) {
        ensureRow(titleId, nowMs)
        updateSubtitle(
            titleId, state, language, forced, hearingImpaired, label, external, commentary, ordinal, externalIdentity, nowMs,
        )
    }

    @Query("DELETE FROM title_track_memory WHERE titleId = :titleId")
    abstract suspend fun delete(titleId: String)

    @Query("DELETE FROM title_track_memory")
    abstract suspend fun deleteAll()
}

/** Reads and writes [TitleTrackMemory]; audio and subtitle choices are remembered independently. */
class TitleTrackMemoryStore(
    private val dao: TitleTrackMemoryDao,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun get(titleId: String): TitleTrackMemory? = dao.get(titleId)?.toModel()

    suspend fun rememberAudio(titleId: String, memory: AudioMemory) = dao.setAudio(titleId, memory, nowMs())

    suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) {
        when (memory) {
            SubtitleMemory.Off ->
                dao.setSubtitle(titleId, TitleTrackMemoryEntity.SUBTITLE_OFF, null, false, false, null, false, false, -1, null, nowMs())
            is SubtitleMemory.Track -> dao.setSubtitle(
                titleId,
                TitleTrackMemoryEntity.SUBTITLE_TRACK,
                memory.language,
                memory.forced,
                memory.hearingImpaired,
                memory.label,
                memory.external,
                memory.commentary,
                memory.ordinal,
                memory.externalIdentity,
                nowMs(),
            )
        }
    }

    suspend fun forget(titleId: String) = dao.delete(titleId)

    suspend fun clear() = dao.deleteAll()

    private fun TitleTrackMemoryEntity.toModel() = TitleTrackMemory(
        audio = audioOrdinal?.let { ordinal ->
            AudioMemory(
                audioLanguage, audioCodec, audioChannels ?: 0, audioLabel,
                audioRole?.let { runCatching { AudioRole.valueOf(it) }.getOrNull() } ?: AudioRole.STANDARD, ordinal,
            )
        },
        subtitle = when (subtitleState) {
            TitleTrackMemoryEntity.SUBTITLE_OFF -> SubtitleMemory.Off
            TitleTrackMemoryEntity.SUBTITLE_TRACK ->
                SubtitleMemory.Track(
                    subtitleLanguage, subtitleForced, subtitleHearingImpaired, subtitleLabel, subtitleExternal,
                    subtitleCommentary, subtitleOrdinal, subtitleExternalIdentity,
                )
            else -> null
        },
    )
}
