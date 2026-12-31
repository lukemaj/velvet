package com.velvet.tv.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.storage.LibraryCatalogsStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryCatalogChoicesStorageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun choices(open: Boolean = true, session: () -> Int = { 1 }) =
        StoredLibraryCatalogChoices(LibraryCatalogsStorage(context), open = { open }, session = session)

    @Test
    fun choicesSurviveARestartAndSignOutClearsThem() {
        val stored = choices()
        stored.set("a", true)
        stored.set("b", true)
        stored.set("a", false)
        assertEquals(setOf("b"), stored.chosen())
        assertEquals("a new instance, as after a restart", setOf("b"), choices().chosen())
        assertTrue(stored.clear())
        assertEquals(emptySet<String>(), choices().chosen())
    }

    @Test
    fun beforeTheAccountsStoresOpenChoicesStayInMemoryForOneSession() {
        var session = 1
        val stored = choices(open = false) { session }
        stored.set("a", true)
        assertEquals(setOf("a"), stored.chosen())
        assertEquals("nothing written to storage", emptySet<String>(), choices().chosen())
        session = 2
        assertEquals("another account does not see them", emptySet<String>(), stored.chosen())
    }
}
