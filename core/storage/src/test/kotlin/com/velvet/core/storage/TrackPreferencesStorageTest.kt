package com.velvet.core.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.tracks.TrackPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TrackPreferencesStorageTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(TrackPreferencesStorage.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun defaultsToEnglishThenPolishWithSpokenMatchingAudio() {
        val storage = TrackPreferencesStorage(context)
        val prefs = storage.preferences.value
        assertEquals(listOf("en", "pl"), prefs.audioLanguages)
        assertNull(prefs.spokenLanguages)
        assertEquals(listOf("en", "pl"), prefs.spoken)
        assertEquals("en", prefs.subtitleLanguage)
        assertEquals(emptyMap<String, String>(), prefs.subtitleLanguageByAudio)
    }

    @Test
    fun roundTripsCustomLanguagesSpokenListAndOverridesAcrossInstances() {
        val first = TrackPreferencesStorage(context)
        first.update {
            TrackPreferences(
                audioLanguages = listOf("pl", "en", "ja"),
                spokenLanguages = listOf("pl", "en"),
                subtitleLanguage = "pl",
                subtitleLanguageByAudio = mapOf("ja" to "en", "ko" to "pl"),
            )
        }

        val reloaded = TrackPreferencesStorage(context)
        assertEquals(
            TrackPreferences(
                audioLanguages = listOf("pl", "en", "ja"),
                spokenLanguages = listOf("pl", "en"),
                subtitleLanguage = "pl",
                subtitleLanguageByAudio = mapOf("ja" to "en", "ko" to "pl"),
            ),
            reloaded.preferences.value,
        )
    }

    @Test
    fun corruptedPreferenceJsonFallsBackToDefaults() {
        context.getSharedPreferences(TrackPreferencesStorage.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("track_preferences_v1", "{not valid json").commit()

        val storage = TrackPreferencesStorage(context)
        assertEquals(TrackPreferences(), storage.preferences.value)
    }

    @Test
    fun sanitizeDropsBlankAndDuplicateCodesAndKeepsEmptySpokenDistinctFromNull() {
        val first = TrackPreferencesStorage(context)
        first.update {
            TrackPreferences(
                audioLanguages = listOf(" en ", "pl", "en", ""),
                spokenLanguages = emptyList(),
                subtitleLanguage = "  ",
                subtitleLanguageByAudio = mapOf("ko" to "en", "" to "pl", "ja" to " "),
            )
        }
        val stored = TrackPreferencesStorage(context).preferences.value
        assertEquals(listOf("en", "pl"), stored.audioLanguages)
        assertEquals(emptyList<String>(), stored.spokenLanguages)
        assertEquals("en", stored.subtitleLanguage)
        assertEquals(mapOf("ko" to "en"), stored.subtitleLanguageByAudio)
    }
}
