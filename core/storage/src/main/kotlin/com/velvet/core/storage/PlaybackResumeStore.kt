package com.velvet.core.storage

import android.content.Context
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.StreamSource
import kotlinx.serialization.json.Json

class PlaybackResumeStore(
    private val dao: PlaybackResumeDao,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val ownedDatabase: VelvetDatabase? = null,
) {
    suspend fun save(record: PlaybackResumeRecord) {
        val entity = PlaybackResumeEntity(
            contentKey = record.contentKey,
            streamSourceJson = json.encodeToString(StreamSource.serializer(), record.source),
            positionMs = record.positionMs.coerceAtLeast(0L),
            durationMs = record.durationMs?.takeIf { it > 0L },
            updatedAtMs = record.updatedAtMs,
            lastResolvedUrl = record.lastResolvedUrl,
        )
        dao.upsert(entity)
    }

    suspend fun get(contentKey: String): PlaybackResumeRecord? =
        dao.getByContentKey(contentKey)?.toModel()

    suspend fun getMostRecent(): PlaybackResumeRecord? =
        dao.getMostRecent()?.toModel()

    suspend fun clear(contentKey: String) {
        dao.deleteByContentKey(contentKey)
    }

    fun close() {
        ownedDatabase?.close()
    }

    private fun PlaybackResumeEntity.toModel(): PlaybackResumeRecord? = runCatching {
        PlaybackResumeRecord(
            contentKey = contentKey,
            source = json.decodeFromString(StreamSource.serializer(), streamSourceJson),
            positionMs = positionMs,
            durationMs = durationMs,
            updatedAtMs = updatedAtMs,
            lastResolvedUrl = lastResolvedUrl,
        )
    }.getOrNull()

    companion object {
        fun create(context: Context): PlaybackResumeStore {
            val db = VelvetDatabase.create(context)
            return PlaybackResumeStore(
                dao = db.playbackResumeDao(),
                ownedDatabase = db,
            )
        }
    }
}
