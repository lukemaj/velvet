package com.velvet.core.storage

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
class LibraryCatalogsStorageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun aNewInstanceReadsTheChosenCatalogsUntilTheyAreCleared() {
        assertEquals(emptySet<String>(), LibraryCatalogsStorage(context).read())
        LibraryCatalogsStorage(context).write(setOf("a", "b"))
        assertEquals(setOf("a", "b"), LibraryCatalogsStorage(context).read())
        assertTrue(LibraryCatalogsStorage(context).clear())
        assertEquals(emptySet<String>(), LibraryCatalogsStorage(context).read())
    }
}
