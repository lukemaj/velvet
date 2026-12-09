package com.velvet.feature.account

import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.feature.api.InMemoryTrackPreferencesRepository
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrackSettingsTest {

    @Test
    fun audioLanguagesCanBeAddedReorderedAndRemovedWithDpad() = runTest {
        val store = InMemoryTrackPreferencesRepository()
        val state = TrackSettingsState(store, backgroundScope)
        runCurrent()

        // Default overview: English, Polish; spoken matches audio.
        assertEquals(TrackSettingsState.Page.Overview, state.page)
        assertEquals("English, Polish", state.rows[0].value)
        assertEquals("Same as audio (English, Polish)", state.rows[1].value)

        // Enter Audio languages editor.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(TrackSettingsState.Page.AudioLanguages, state.page)
        assertEquals(listOf("1. English", "2. Polish", "Add audio language"), state.rows.map { it.label })

        // Move to Polish (index 1) -> OK -> Move up (index 0 in action menu).
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.menu.isOpen)
        assertEquals("Move up", state.menu.menu!!.items[0].label)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("pl", "en"), store.preferences.value.audioLanguages)
        assertEquals("focus follows the moved language", 0, state.focus.index)

        // Add a language (first available is Spanish "es").
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Down)
        assertEquals("Add audio language", state.rows[state.focus.index].label)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.menu.isOpen)
        assertEquals("Spanish", state.menu.menu!!.items[0].label)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("pl", "en", "es"), store.preferences.value.audioLanguages)

        // Remove Spanish (focus is on index 2) -> OK -> Move up (0), Remove (1).
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Down)
        assertEquals("Remove", state.menu.menu!!.items[1].label)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("pl", "en"), store.preferences.value.audioLanguages)

        // Back returns to Overview with focus on Audio languages (row 0).
        assertTrue(state.onRemoteKey(RemoteKey.Back))
        assertEquals(TrackSettingsState.Page.Overview, state.page)
        assertEquals(0, state.focus.index)
        // Back on Overview returns false so the navigator pops the screen.
        assertFalse(state.onRemoteKey(RemoteKey.Back))
    }

    @Test
    fun spokenLanguagesDefaultsToAudioListAndCanBeCustomizedSeparately() = runTest {
        val store = InMemoryTrackPreferencesRepository()
        val state = TrackSettingsState(store, backgroundScope)
        runCurrent()

        // Navigate to Spoken languages (row 1) -> Enter.
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(TrackSettingsState.Page.SpokenLanguages, state.page)
        assertEquals(1, state.rows.size)
        assertEquals("On", state.rows[0].action)

        // Toggle "Match audio languages" Off -> copies audio list as editable spoken list.
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("en", "pl"), store.preferences.value.spokenLanguages)
        assertEquals("Off", state.rows[0].action)
        assertEquals(listOf("Match audio languages", "1. English", "2. Polish", "Add spoken language"), state.rows.map { it.label })

        // Remove Polish from spoken languages (row 2).
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter) // opens actions for Polish: Move up (0), Remove (1)
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("en"), store.preferences.value.spokenLanguages)

        // Toggle "Match audio languages" back On -> spokenLanguages becomes null again.
        state.onRemoteKey(RemoteKey.Up)
        assertEquals(0, state.focus.index)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertNull(store.preferences.value.spokenLanguages)
        assertEquals(listOf("en", "pl"), store.preferences.value.spoken)
    }

    @Test
    fun perAudioLanguageSubtitleOverrideCanBeAddedChangedAndRemoved() = runTest {
        val store = InMemoryTrackPreferencesRepository(
            TrackPreferences(audioLanguages = listOf("en", "pl"), subtitleLanguage = "en"),
        )
        val state = TrackSettingsState(store, backgroundScope)
        runCurrent()

        // Go to row 3 ("Subtitles by audio language") and open.
        repeat(3) { state.onRemoteKey(RemoteKey.Down) }
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(TrackSettingsState.Page.SubtitleOverrides, state.page)
        assertEquals(listOf("Add override"), state.rows.map { it.label })

        // Open Add override -> pick first audio language (English) -> pick Polish (index 1).
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("Audio language", state.menu.menu!!.title)
        state.onRemoteKey(RemoteKey.Enter) // picks "en" -> opens subtitle picker
        assertTrue(state.menu.isOpen)
        assertEquals("Subtitles for English audio", state.menu.menu!!.title)
        state.onRemoteKey(RemoteKey.Down) // Polish
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(mapOf("en" to "pl"), store.preferences.value.subtitleLanguageByAudio)
        assertEquals(listOf("English audio", "Add override"), state.rows.map { it.label })
        assertEquals("Polish subtitles", state.rows[0].value)

        // Remove override (row 0 -> OK -> Down to Remove -> Enter).
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(emptyMap<String, String>(), store.preferences.value.subtitleLanguageByAudio)
        assertEquals(0, state.focus.index)
    }

    @Test
    fun confirmingAlreadyCheckedRegionalLanguageKeepsFullBcp47Tag() = runTest {
        val store = InMemoryTrackPreferencesRepository(
            TrackPreferences(
                audioLanguages = listOf("en", "pl"),
                subtitleLanguage = "pt-br",
                subtitleLanguageByAudio = mapOf("ja" to "pt-br", "ko" to "zh-hant-tw"),
            ),
        )
        val state = TrackSettingsState(store, backgroundScope)
        runCurrent()

        // Default subtitle language (row 2): open picker -> already-checked row is "Portuguese (Brazil)", confirming keeps "pt-br".
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.menu.isOpen)
        val defaultMenu = state.menu.menu!!
        assertEquals("Portuguese (Brazil)", defaultMenu.items[defaultMenu.selected].label)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals("pt-br stays pt-br when confirmed", "pt-br", store.preferences.value.subtitleLanguage)

        // Per-audio overrides (row 3): confirm both "pt-br" (catalog regional) and "zh-hant-tw" (custom regional) verbatim.
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(TrackSettingsState.Page.SubtitleOverrides, state.page)

        // First override: ja -> pt-br.
        state.onRemoteKey(RemoteKey.Enter) // opens action menu
        state.onRemoteKey(RemoteKey.Enter) // "Change subtitle language"
        val jaMenu = state.menu.menu!!
        assertEquals("Portuguese (Brazil)", jaMenu.items[jaMenu.selected].label)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals("pt-br", store.preferences.value.subtitleLanguageByAudio["ja"])

        // Second override: ko -> zh-hant-tw.
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter) // opens action menu
        state.onRemoteKey(RemoteKey.Enter) // "Change subtitle language"
        val koMenu = state.menu.menu!!
        assertEquals(0, koMenu.selected)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals("zh-hant-tw", store.preferences.value.subtitleLanguageByAudio["ko"])
    }

    @Test
    fun singleRemainingAudioLanguageOffersNoDeadEditAction() = runTest {
        val store = InMemoryTrackPreferencesRepository(
            TrackPreferences(audioLanguages = listOf("en", "pl")),
        )
        val state = TrackSettingsState(store, backgroundScope)
        runCurrent()

        // Enter Audio languages editor.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("Edit", state.rows[0].action)
        assertEquals("Edit", state.rows[1].action)

        // Remove Polish -> only English remains.
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter) // Move up (0), Remove (1)
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()

        assertEquals(listOf("en"), store.preferences.value.audioLanguages)
        assertEquals("single audio language row has no dead Edit action", "", state.rows[0].action)

        // Pressing Enter on the sole audio language row does not open a menu.
        state.onRemoteKey(RemoteKey.Enter)
        assertFalse(state.menu.isOpen)
    }

    @Test
    fun settingsListContentPaddingAccommodatesFocusedRowScaleWithoutClipping() {
        val horizontalOverflowEachSide = SETTINGS_LIST_ROW_WIDTH_PX * (SETTINGS_LIST_FOCUS_SCALE - 1f) / 2f
        val verticalOverflowEachSide = 108f * (SETTINGS_LIST_FOCUS_SCALE - 1f) / 2f
        assertTrue(
            "horizontal contentPadding ($SETTINGS_LIST_HORIZONTAL_PADDING_PX) must exceed 1.02 scale overflow ($horizontalOverflowEachSide)",
            SETTINGS_LIST_HORIZONTAL_PADDING_PX >= horizontalOverflowEachSide,
        )
        assertTrue(
            "vertical contentPadding ($SETTINGS_LIST_VERTICAL_PADDING_PX) must exceed 1.02 scale overflow ($verticalOverflowEachSide)",
            SETTINGS_LIST_VERTICAL_PADDING_PX >= verticalOverflowEachSide,
        )
    }
}
