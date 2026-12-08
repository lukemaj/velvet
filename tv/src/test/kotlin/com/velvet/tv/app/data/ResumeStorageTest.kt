package com.velvet.tv.app.data

import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.feature.api.SourcePick
import com.velvet.tv.app.decodePick
import com.velvet.tv.app.encodePick
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The frozen player engine writes the source it plays and the address it
 * resolved into its resume record. These drive the real store over the app's
 * table wrapper and look at what would be on disk.
 */
class ResumeStorageTest {
    /** The table, in memory: exactly what was handed to it. */
    private class Table : PlaybackResumeDao {
        val rows = LinkedHashMap<String, PlaybackResumeEntity>()
        override suspend fun upsert(entity: PlaybackResumeEntity) {
            rows[entity.contentKey] = entity
        }
        override suspend fun getByContentKey(contentKey: String) = rows[contentKey]
        override suspend fun getMostRecent() = rows.values.maxByOrNull { it.updatedAtMs }
        override suspend fun deleteByContentKey(contentKey: String) {
            rows.remove(contentKey)
        }
    }

    private val secretUrl = "https://media.invalid/film.mkv?token=SECRET-TOKEN"
    private val resolved = "http://server.invalid:11470/SECRET-RESOLVED/0"

    @Test
    fun whatThePlayerWritesReachesTheTableWithoutAddressHeadersOrTrackers() = runTest {
        val table = Table()
        val store = PlaybackResumeStore(dao = CredentialFreeResumeDao(table))
        store.save(
            PlaybackResumeRecord(
                contentKey = "direct", source = StreamSource.DirectHttp(url = secretUrl, requestHeaders = mapOf("Authorization" to "Bearer SECRET-HEADER")),
                positionMs = 61_000L, durationMs = 7_200_000L, updatedAtMs = 5L, lastResolvedUrl = resolved,
            ),
        )
        store.save(
            PlaybackResumeRecord(
                contentKey = "torrent",
                source = StreamSource.RemoteTorrent(
                    infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", fileIdx = 2,
                    sources = listOf("tracker:https://t.invalid/announce?passkey=SECRET-PASSKEY"),
                ),
                positionMs = 9_000L, durationMs = 1_000_000L, updatedAtMs = 6L, lastResolvedUrl = resolved,
            ),
        )

        val onDisk = table.rows.values.joinToString("\n") { it.toString() }
        assertFalse(onDisk, onDisk.contains("SECRET"))
        table.rows.values.forEach { assertNull(it.lastResolvedUrl) }
        // The position, which is the point of the record, is kept.
        assertEquals(61_000L, store.get("direct")?.positionMs)
        assertEquals(9_000L, store.get("torrent")?.positionMs)
    }

    @Test
    fun aRowLeftByAnEarlierBuildIsNeverHandedBackWithItsAddress() = runTest {
        val table = Table()
        // Written straight to the table, as a build without the wrapper did.
        PlaybackResumeStore(dao = table).save(
            PlaybackResumeRecord(
                contentKey = "old", source = StreamSource.DirectHttp(url = secretUrl), positionMs = 30_000L, durationMs = 100_000L,
                updatedAtMs = 1L, lastResolvedUrl = resolved,
            ),
        )
        val store = PlaybackResumeStore(dao = CredentialFreeResumeDao(table))

        val read = store.get("old")!!
        assertNull(read.lastResolvedUrl)
        assertFalse((read.source as StreamSource.DirectHttp).url.contains("SECRET"))
        assertEquals(30_000L, read.positionMs)
        assertNull(store.getMostRecent()?.lastResolvedUrl)
    }

    @Test
    fun aStoredRowIsCleanedTheSameWayByTheStartUpPass() {
        val stored = PlaybackResumeEntity("k", """{"type":"direct_http","url":"$secretUrl"}""", 1L, 2L, 3L, resolved)
        val clean = stored.clean()
        assertFalse(clean.toString().contains("SECRET"))
        assertEquals(1L, clean.positionMs)
        // Text that is no source at all is replaced, not kept unread.
        assertFalse(cleanSourceJson("SECRET not json").contains("SECRET"))
    }

    @Test
    fun aRememberedPickSurvivesStorageAndAnOlderEntryIsDropped() {
        assertEquals(SourcePick("ab12", "Addon|4K|HDR10|"), decodePick(encodePick(SourcePick("ab12", "Addon|4K|HDR10|"))))
        assertEquals(SourcePick(null, "group"), decodePick(encodePick(SourcePick(null, "group"))))
        // An entry from before picks named the exact stream has no separator.
        assertNull(decodePick("Addon|4K|HDR10|"))
        assertNull(decodePick(null))
    }
}
