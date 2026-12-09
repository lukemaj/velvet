package com.velvet.tv.app

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.tvprovider.media.tv.TvContractCompat
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.WatchProgress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The publisher against a content provider standing where the TV's own
 * launcher provider stands: every read and write goes through the resolver,
 * as on a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchNextProviderTest {
    /** The launcher's Watch Next table, in memory. */
    class LauncherTable : ContentProvider() {
        val rows = LinkedHashMap<Long, ContentValues>()
        var nextId = 1L

        /** A provider that is busy or restarting answers a query with no cursor at all. */
        var readsFail = false

        /** A provider that refuses a delete, as one does when the app lost its permission or the provider died. */
        var deletesFail = false

        /** What a delete answers when set. The resolver itself answers -1 when its call to the provider failed. */
        var deleteAnswer: Int? = null

        /** A provider that says it deleted and did not. */
        var deletesDoNothing = false

        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
            if (readsFail) return null
            val columns = projection ?: arrayOf("_id")
            return MatrixCursor(columns).apply {
                rows.forEach { (id, values) -> addRow(columns.map { if (it == "_id") id else values.get(it) }) }
            }
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = nextId++
            rows[id] = ContentValues(values)
            return ContentUris.withAppendedId(uri, id)
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            val id = ContentUris.parseId(uri)
            if (id !in rows) return 0
            rows[id] = ContentValues(values)
            return 1
        }

        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            if (deletesFail) throw SecurityException("refused")
            deleteAnswer?.let { return it }
            if (deletesDoNothing) return 0
            // The table's own address means every row of the calling app; a row's address means that row.
            if (uri == TvContractCompat.WatchNextPrograms.CONTENT_URI) return rows.size.also { rows.clear() }
            return if (rows.remove(ContentUris.parseId(uri)) != null) 1 else 0
        }

        override fun getType(uri: Uri): String? = null

        fun titles(): List<String> = rows.values.map { it.getAsString(TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID) }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var launcher: LauncherTable
    private lateinit var publisher: WatchNextPublisher

    private fun item(id: String) = ContinueItem(Title(id, "Fixture $id", TitleKind.Movie), WatchProgress(fraction = 0.5f, remainingMinutes = 30))
    private val two = listOf(item("movie:one"), item("movie:two"))

    @Before
    fun setUp() {
        launcher = Robolectric.buildContentProvider(LauncherTable::class.java).create(TvContractCompat.AUTHORITY).get()
        publisher = WatchNextPublisher(context)
    }

    private fun sync(items: List<ContinueItem>) = runBlocking { publisher.sync(items) }

    @Test
    fun aSyncAddsThenUpdatesOneRowPerTitleAndTakesOffWhatLeft() {
        assertEquals(2, sync(two).added)
        assertEquals(listOf("movie:one", "movie:two"), launcher.titles())
        assertEquals(2, sync(two).updated)
        assertEquals(2, launcher.rows.size)
        sync(two.take(1))
        assertEquals(listOf("movie:one"), launcher.titles())
    }

    @Test
    fun whenTheRowCannotBeReadNothingIsAddedToIt() {
        sync(two)
        launcher.readsFail = true

        val result = sync(two)

        assertEquals("no title is on the launcher twice", listOf("movie:one", "movie:two"), launcher.titles())
        assertEquals(0, result.added)
        assertEquals(1, result.failed)
    }

    @Test
    fun rowsRepeatedByAnEarlierFaultAreBroughtBackToOnePerTitle() {
        sync(two)
        // What a sync that could not read the row used to leave: the same titles again.
        launcher.rows.values.toList().forEach { launcher.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, it) }
        assertEquals(4, launcher.rows.size)

        sync(two)

        assertEquals(listOf("movie:one", "movie:two"), launcher.titles().sorted())
    }

    @Test
    fun signingOutLeavesNoCardEvenWithRepeatsAndAnUnreadableRow() {
        sync(two)
        launcher.rows.values.toList().forEach { launcher.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, it) }
        launcher.readsFail = true

        sync(emptyList())

        assertEquals(emptyList<String>(), launcher.titles())
    }

    @Test
    fun clearingTakesEveryCardOffAndSaysSoHonestly() {
        sync(two)
        assertEquals(true, runBlocking { publisher.clear() })
        assertEquals(emptyList<String>(), launcher.titles())

        sync(two.take(1))
        launcher.deletesFail = true
        assertEquals("a refused delete is reported, not passed off as done", false, runBlocking { publisher.clear() })
        assertEquals(listOf("movie:one"), launcher.titles())
    }

    @Test
    fun aClearIsOnlyDoneWhenTheLauncherIsSeenToHoldNothing() {
        sync(two)
        // The call to the provider failed underneath: the resolver reports a negative count.
        // That is a failure whatever a later look at the table shows.
        launcher.deleteAnswer = -1
        launcher.rows.clear()
        assertEquals(false, runBlocking { publisher.clear() })
        sync(two.also { launcher.deleteAnswer = null })

        // The provider says nothing was wrong and leaves the cards where they are.
        launcher.deletesDoNothing = true
        assertEquals(false, runBlocking { publisher.clear() })

        // The cards go, but the table cannot be read to make sure.
        launcher.deletesDoNothing = false
        launcher.readsFail = true
        assertEquals(false, runBlocking { publisher.clear() })

        // Deleted, and seen to be empty.
        sync(two.also { launcher.readsFail = false })
        assertEquals(true, runBlocking { publisher.clear() })
        assertEquals(emptyList<String>(), launcher.titles())
    }
}
