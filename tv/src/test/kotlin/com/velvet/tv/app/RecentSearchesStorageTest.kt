package com.velvet.tv.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecentSearchesStorageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun keepsTheLastEightNewestFirstAcrossRestartsAndSignOutClearsThem() {
        val stored = StoredRecentSearches(context, open = { true }, session = { 1 })
        (1..9).forEach { stored.remember("query $it") }
        stored.remember("QUERY 5")
        val expected = listOf("QUERY 5", "query 9", "query 8", "query 7", "query 6", "query 4", "query 3", "query 2")
        assertEquals(expected, stored.recent())
        assertEquals("a new instance reads the same list", expected, StoredRecentSearches(context, open = { true }, session = { 1 }).recent())
        assertTrue(stored.clear())
        assertEquals(emptyList<String>(), stored.recent())
    }

    @Test
    fun beforeTheAccountsStoresOpenSearchesStayInMemoryForOneSession() {
        var session = 1
        val stored = StoredRecentSearches(context, open = { false }, session = { session })
        stored.remember("dune")
        assertEquals(listOf("dune"), stored.recent())
        assertEquals("nothing written to storage", emptyList<String>(), StoredRecentSearches(context, open = { true }, session = { 1 }).recent())
        session = 2
        assertEquals(emptyList<String>(), stored.recent())
    }
}
