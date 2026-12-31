package com.velvet.feature.account

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.feature.api.InMemoryTrackPreferencesRepository
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import com.velvet.ui.px
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real Compose render tests verifying that [SettingsScreen] and [TrackSettingsScreen] lay out
 * focus-scale padding inside their LazyColumns without clipping and render the modal scrim above
 * the list whenever a popup menu opens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class SettingsScreenRenderTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun trackSettingsScreenRendersListPaddingForFocusScaleAndShowsModalScrimForPopupMenu() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val prefs = InMemoryTrackPreferencesRepository(TrackPreferences())
        val state = TrackSettingsState(prefs, scope)
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px).testTag("tv_root")) {
                        TrackSettingsScreen(state)
                    }
                }
            }
            composeRule.waitForIdle()

            // Verify actual rendered LazyColumn contentPadding insets exceed the 1.02x focus-scale overflow.
            val listBounds = composeRule.onNodeWithTag(SETTINGS_LIST_TEST_TAG).getBoundsInRoot()
            val firstRowBounds = composeRule.onAllNodesWithContentDescription("Audio languages", substring = true)[0]
                .getBoundsInRoot()
            val rowWidth = (firstRowBounds.right - firstRowBounds.left).value
            val rowHeight = (firstRowBounds.bottom - firstRowBounds.top).value
            val leftInset = (firstRowBounds.left - listBounds.left).value
            val rightInset = (listBounds.right - firstRowBounds.right).value
            val topInset = (firstRowBounds.top - listBounds.top).value
            val expectedHorizontalOverflow = rowWidth * (SETTINGS_LIST_FOCUS_SCALE - 1f) / 2f
            val expectedVerticalOverflow = rowHeight * (SETTINGS_LIST_FOCUS_SCALE - 1f) / 2f

            assertTrue(
                "rendered left inset ($leftInset dp) must accommodate 1.02x scale overflow ($expectedHorizontalOverflow dp)",
                leftInset >= expectedHorizontalOverflow,
            )
            assertTrue(
                "rendered right inset ($rightInset dp) must accommodate 1.02x scale overflow ($expectedHorizontalOverflow dp)",
                rightInset >= expectedHorizontalOverflow,
            )
            assertTrue(
                "rendered top inset ($topInset dp) must accommodate 1.02x scale overflow ($expectedVerticalOverflow dp)",
                topInset >= expectedVerticalOverflow,
            )

            // No popup scrim while menu is closed.
            composeRule.onNodeWithTag(SETTINGS_MENU_SCRIM_TEST_TAG).assertDoesNotExist()

            // Move to "Default subtitle language" (row 2) and press Enter to open popup menu.
            composeRule.runOnIdle {
                state.onRemoteKey(RemoteKey.Down)
                state.onRemoteKey(RemoteKey.Down)
                state.onRemoteKey(RemoteKey.Enter)
            }
            composeRule.waitForIdle()

            // Modal scrim and popup menu both render on screen; scrim covers the full TV viewport.
            val rootBounds = composeRule.onNodeWithTag("tv_root").getBoundsInRoot()
            val scrimNode = composeRule.onNodeWithTag(SETTINGS_MENU_SCRIM_TEST_TAG)
            scrimNode.assertIsDisplayed()
            val scrimBounds = scrimNode.getBoundsInRoot()
            assertTrue("scrim covers full viewport width", (scrimBounds.right - scrimBounds.left) >= (rootBounds.right - rootBounds.left))
            assertTrue("scrim covers full viewport height", (scrimBounds.bottom - scrimBounds.top) >= (rootBounds.bottom - rootBounds.top))
            // Both the list row behind the scrim (a single zoneItem button node) and the PopupMenu title render at 1080p TV coordinates.
            composeRule.onNodeWithContentDescription("Default subtitle language", substring = true).assertExists()
            val popupTitle = composeRule.onNodeWithText("Default subtitle language")
            popupTitle.assertIsDisplayed()
            val titleLeft = popupTitle.getBoundsInRoot().left.value
            assertTrue("popup title renders at menu x offset ($titleLeft dp)", titleLeft >= 290f)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settingsScreenRendersListPaddingForFocusScaleAndShowsModalScrimForPopupMenu() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val fakeClient = FakeVelvetDataClient()
        val nav = object : AccountNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun openTab(tab: Tab) = Unit
            override fun openTextEntry(spec: TextEntrySpec) = Unit
            override fun openTraktConnect() = Unit
            override fun openAddons() = Unit
            override fun openAbout() = Unit
            override fun openTraktLists() = Unit
            override fun openTrackSettings() = Unit
            override fun openLibraryCatalogs() = Unit
            override fun accountChanged() = Unit
            override fun signedIn() = Unit
            override fun signOut() = Unit
            override fun serverChanged() = Unit
            override fun message(text: String) = Unit
        }
        val state = SettingsState(
            account = fakeClient.account,
            nav = nav,
            scope = scope,
            trackPreferences = InMemoryTrackPreferencesRepository(),
        )
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px).testTag("tv_root")) {
                        SettingsScreen(state)
                    }
                }
            }
            composeRule.waitForIdle()

            val listBounds = composeRule.onNodeWithTag(SETTINGS_LIST_TEST_TAG).getBoundsInRoot()
            val firstRowBounds = composeRule.onAllNodesWithContentDescription("Stremio account", substring = true)[0]
                .getBoundsInRoot()
            val rowWidth = (firstRowBounds.right - firstRowBounds.left).value
            val rowHeight = (firstRowBounds.bottom - firstRowBounds.top).value
            val leftInset = (firstRowBounds.left - listBounds.left).value
            val rightInset = (listBounds.right - firstRowBounds.right).value
            val topInset = (firstRowBounds.top - listBounds.top).value
            val expectedHorizontalOverflow = rowWidth * (SETTINGS_LIST_FOCUS_SCALE - 1f) / 2f
            val expectedVerticalOverflow = rowHeight * (SETTINGS_LIST_FOCUS_SCALE - 1f) / 2f

            assertTrue("SettingsScreen left inset ($leftInset dp) >= $expectedHorizontalOverflow dp", leftInset >= expectedHorizontalOverflow)
            assertTrue("SettingsScreen right inset ($rightInset dp) >= $expectedHorizontalOverflow dp", rightInset >= expectedHorizontalOverflow)
            assertTrue("SettingsScreen top inset ($topInset dp) >= $expectedVerticalOverflow dp", topInset >= expectedVerticalOverflow)

            composeRule.onNodeWithTag(SETTINGS_MENU_SCRIM_TEST_TAG).assertDoesNotExist()

            // Press Enter on row 0 ("Stremio account") to open the sign-out confirmation PopupMenu.
            composeRule.runOnIdle {
                state.onRemoteKey(RemoteKey.Enter)
            }
            composeRule.waitForIdle()

            val rootBounds = composeRule.onNodeWithTag("tv_root").getBoundsInRoot()
            val scrimNode = composeRule.onNodeWithTag(SETTINGS_MENU_SCRIM_TEST_TAG)
            scrimNode.assertIsDisplayed()
            val scrimBounds = scrimNode.getBoundsInRoot()
            assertTrue("SettingsScreen scrim covers full viewport width", (scrimBounds.right - scrimBounds.left) >= (rootBounds.right - rootBounds.left))
            assertTrue("SettingsScreen scrim covers full viewport height", (scrimBounds.bottom - scrimBounds.top) >= (rootBounds.bottom - rootBounds.top))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aboutScreenShowsTheTmdbNoticeAndLogoInsideThe1080pViewport() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                Box(Modifier.size(1920.px, 1080.px).testTag("tv_root")) { AboutScreen(AboutState("test")) }
            }
        }
        composeRule.waitForIdle()
        val logo = composeRule.onNodeWithContentDescription("TMDB logo").assertIsDisplayed().getBoundsInRoot()
        val notice = composeRule.onNodeWithText("This product uses the TMDB API but is not endorsed or certified by TMDB.", substring = true).getBoundsInRoot()
        assertTrue("logo has a visible size", (logo.right - logo.left).value > 0f && (logo.bottom - logo.top).value > 0f)
        assertTrue("logo fits the 1080p screen (bottom ${logo.bottom})", logo.bottom.value <= 540f)
        assertTrue("notice fits the 1080p screen (bottom ${notice.bottom})", notice.bottom.value <= 540f)
    }
}
