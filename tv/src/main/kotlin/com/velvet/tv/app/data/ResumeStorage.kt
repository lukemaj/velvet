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

/**
 * A stored source with everything reusable taken out: no address, no request
 * headers, no tracker list. Text that is not a source at all becomes a
 * placeholder, so nothing unread is ever kept.
 */
fun cleanSourceJson(stored: String): String {
    val source = runCatching { json.decodeFromString(StreamSource.serializer(), stored) }.getOrNull()
    val clean = source?.let(::withoutCredentials) ?: StreamSource.DirectHttp(url = "https://resume.invalid/")
    return json.encodeToString(StreamSource.serializer(), clean)
}

/** A resume row as the product app keeps it: where and how far, never how to fetch it. */
fun PlaybackResumeEntity.clean(): PlaybackResumeEntity = copy(streamSourceJson = cleanSourceJson(streamSourceJson), lastResolvedUrl = null)

/**
 * The resume table as the product app uses it. Every row is cleaned on its way
 * in and again on its way out, whoever writes it: the player engine writes
 * the source it is playing and the address it resolved, and neither reaches
 * the disk. Nothing depends on a later clean-up that a dying process could skip.
 */
class CredentialFreeResumeDao(private val rows: PlaybackResumeDao) : PlaybackResumeDao {
    override suspend fun upsert(entity: PlaybackResumeEntity) = rows.upsert(entity.clean())
    override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = rows.getByContentKey(contentKey)?.clean()
    override suspend fun getMostRecent(): PlaybackResumeEntity? = rows.getMostRecent()?.clean()
    override suspend fun deleteByContentKey(contentKey: String) = rows.deleteByContentKey(contentKey)
}

/** The resume table the player engines get, and the two whole-table jobs the app runs itself. */
class ResumeStorage(private val database: VelvetDatabase) {
    constructor(context: Context) : this(VelvetDatabase.create(context))

    /** The table with every row cleaned on its way in and out. */
    val rows: PlaybackResumeDao = CredentialFreeResumeDao(database.playbackResumeDao())

    /** Rows written by an earlier build may still hold an address or headers. Run once at start. */
    suspend fun cleanAll() = withContext(Dispatchers.IO) {
        val found = ArrayList<Pair<String, String>>()
        database.query("SELECT contentKey, streamSourceJson FROM playback_resume", null).use { c ->
            while (c.moveToNext()) found += c.getString(0) to c.getString(1)
        }
        val writable = database.openHelper.writableDatabase
        for ((key, source) in found) {
            writable.execSQL(
                "UPDATE playback_resume SET streamSourceJson = ?, lastResolvedUrl = NULL WHERE contentKey = ?",
                arrayOf<Any>(cleanSourceJson(source), key),
            )
        }
    }

    /**
     * An account left this TV for good: its positions go with it. Only its own:
     * every resume key begins with the account's scope, and this may run after
     * the next account has already saved rows.
     */
    suspend fun deleteFor(accountScope: String) = withContext(Dispatchers.IO) {
        database.openHelper.writableDatabase.execSQL(
            "DELETE FROM playback_resume WHERE substr(contentKey, 1, ?) = ?",
            arrayOf<Any>(accountScope.length + 1, "$accountScope|"),
        )
    }
}
