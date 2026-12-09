package com.velvet.core.storage.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.velvet.core.model.tracks.SeriesTrackMemory
import com.velvet.core.model.tracks.SubtitleMemory

/**
 * The audio and subtitle choice the viewer last made by hand for one series, keyed by the
 * Stremio meta id. [subtitleState] is null when no subtitle choice was made, [SUBTITLE_OFF] or
 * [SUBTITLE_TRACK]; the subtitle columns describe the track only for [SUBTITLE_TRACK].
 */
@Entity(tableName = "series_track_memory")
data class SeriesTrackMemoryEntity(
    @PrimaryKey val seriesId: String,
    val audioLanguage: String?,
    val subtitleState: String?,
    val subtitleLanguage: String?,
    val subtitleForced: Boolean,
    val subtitleHearingImpaired: Boolean,
    val subtitleLabel: String?,
    val updatedAtMs: Long,
) {
    companion object {
        const val SUBTITLE_OFF = "off"
        const val SUBTITLE_TRACK = "track"
    }
}

/** Adds [SeriesTrackMemoryEntity]'s table; every other table is untouched. */
val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `series_track_memory` (" +
                "`seriesId` TEXT NOT NULL, `audioLanguage` TEXT, `subtitleState` TEXT, " +
                "`subtitleLanguage` TEXT, `subtitleForced` INTEGER NOT NULL, " +
                "`subtitleHearingImpaired` INTEGER NOT NULL, `subtitleLabel` TEXT, " +
                "`updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`seriesId`))",
        )
    }
}

@Dao
abstract class SeriesTrackMemoryDao {
    @Query("SELECT * FROM series_track_memory WHERE seriesId = :seriesId LIMIT 1")
    abstract suspend fun get(seriesId: String): SeriesTrackMemoryEntity?

    @Query(
        "INSERT OR IGNORE INTO series_track_memory " +
            "(seriesId, subtitleForced, subtitleHearingImpaired, updatedAtMs) VALUES (:seriesId, 0, 0, :nowMs)",
    )
    protected abstract suspend fun ensureRow(seriesId: String, nowMs: Long)

    @Query("UPDATE series_track_memory SET audioLanguage = :language, updatedAtMs = :nowMs WHERE seriesId = :seriesId")
    protected abstract suspend fun updateAudio(seriesId: String, language: String?, nowMs: Long)

    @Query(
        "UPDATE series_track_memory SET subtitleState = :state, subtitleLanguage = :language, " +
            "subtitleForced = :forced, subtitleHearingImpaired = :hearingImpaired, subtitleLabel = :label, " +
            "updatedAtMs = :nowMs WHERE seriesId = :seriesId",
    )
    protected abstract suspend fun updateSubtitle(
        seriesId: String,
        state: String,
        language: String?,
        forced: Boolean,
        hearingImpaired: Boolean,
        label: String?,
        nowMs: Long,
    )

    @Transaction
    open suspend fun setAudio(seriesId: String, language: String?, nowMs: Long) {
        ensureRow(seriesId, nowMs)
        updateAudio(seriesId, language, nowMs)
    }

    @Transaction
    open suspend fun setSubtitle(
        seriesId: String,
        state: String,
        language: String?,
        forced: Boolean,
        hearingImpaired: Boolean,
        label: String?,
        nowMs: Long,
    ) {
        ensureRow(seriesId, nowMs)
        updateSubtitle(seriesId, state, language, forced, hearingImpaired, label, nowMs)
    }

    @Query("DELETE FROM series_track_memory WHERE seriesId = :seriesId")
    abstract suspend fun delete(seriesId: String)
}

/** Reads and writes [SeriesTrackMemory]; audio and subtitle choices are remembered independently. */
class SeriesTrackMemoryStore(
    private val dao: SeriesTrackMemoryDao,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun get(seriesId: String): SeriesTrackMemory? = dao.get(seriesId)?.toModel()

    suspend fun rememberAudio(seriesId: String, language: String?) = dao.setAudio(seriesId, language, nowMs())

    suspend fun rememberSubtitle(seriesId: String, memory: SubtitleMemory) {
        when (memory) {
            SubtitleMemory.Off ->
                dao.setSubtitle(seriesId, SeriesTrackMemoryEntity.SUBTITLE_OFF, null, false, false, null, nowMs())
            is SubtitleMemory.Track -> dao.setSubtitle(
                seriesId,
                SeriesTrackMemoryEntity.SUBTITLE_TRACK,
                memory.language,
                memory.forced,
                memory.hearingImpaired,
                memory.label,
                nowMs(),
            )
        }
    }

    suspend fun forget(seriesId: String) = dao.delete(seriesId)

    private fun SeriesTrackMemoryEntity.toModel() = SeriesTrackMemory(
        audioLanguage = audioLanguage,
        subtitle = when (subtitleState) {
            SeriesTrackMemoryEntity.SUBTITLE_OFF -> SubtitleMemory.Off
            SeriesTrackMemoryEntity.SUBTITLE_TRACK ->
                SubtitleMemory.Track(subtitleLanguage, subtitleForced, subtitleHearingImpaired, subtitleLabel)
            else -> null
        },
    )
}
