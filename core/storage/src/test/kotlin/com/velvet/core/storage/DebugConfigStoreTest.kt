package com.velvet.core.storage

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DebugConfigStoreTest {
    @Test
    fun theSubtitleChoiceIsKeptPerContent() {
        val store = DebugConfigStore(ApplicationProvider.getApplicationContext())
        assertNull(store.getSubtitleChoice("a"))
        store.saveSubtitleChoice("a", enabled = true, language = "pl")
        store.saveSubtitleChoice("b", enabled = false, language = null)
        assertEquals(SubtitleChoice(true, "pl"), store.getSubtitleChoice("a"))
        assertEquals(SubtitleChoice(false, null), store.getSubtitleChoice("b"))
    }
}
