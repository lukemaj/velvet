package com.velvet.tv.app.data

import android.content.Context
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.core.storage.VelvetDatabase
import com.velvet.feature.player.withoutCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }

fun cleanSourceJson(stored: String): String {
    val source = runCatching { json.decodeFromString(StreamSource.serializer(), stored) }.getOrNull()
    val clean = source?.let(::withoutCredentials) ?: StreamSource.DirectHttp(url = "https://resume.invalid/")
    return json.encodeToString(StreamSource.serializer(), clean)
}

fun PlaybackResumeEntity.clean(): PlaybackResumeEntity = copy(streamSourceJson = cleanSourceJson(streamSourceJson), lastResolvedUrl = null)

class CredentialFreeResumeDao(private val rows: PlaybackResumeDao) : PlaybackResumeDao {
    override suspend fun upsert(entity: PlaybackResumeEntity) = rows.upsert(entity.clean())
    override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = rows.getByContentKey(contentKey)?.clean()
    override suspend fun getMostRecent(): PlaybackResumeEntity? = rows.getMostRecent()?.clean()
    override suspend fun deleteByContentKey(contentKey: String) = rows.deleteByContentKey(contentKey)
}

class ResumeStorage(private val database: VelvetDatabase) {
    constructor(context: Context) : this(VelvetDatabase.create(context))

    val rows: PlaybackResumeDao = CredentialFreeResumeDao(database.playbackResumeDao())

    suspend fun cleanAll() = withContext(Dispatchers.IO) {
        val found = ArrayList<Pair<String, String>>()
        database.query("SELECT contentKey, streamSourceJson FROM playback_resume", null).use { c ->
            while (c.moveToNext()) found += c.getString(0) to c.getString(1)
        }
        val writable = database.openHelper.writableDatabase
        for ((key, source) in found) {
            writable.execSQL("UPDATE playback_resume SET streamSourceJson = ?, lastResolvedUrl = NULL WHERE contentKey = ?", arrayOf<Any>(cleanSourceJson(source), key))
        }
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        database.openHelper.writableDatabase.execSQL("DELETE FROM playback_resume")
    }
}
