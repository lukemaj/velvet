package com.velvet.feature.account

import com.velvet.core.data.AccountRepository
import com.velvet.core.data.CredentialsNotPersistedException
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.AccountState
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Settings list, whose rows come and go with the account's state. */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsStateTest {
    private val connected = AccountState(
        stremioSignedIn = true, stremioUser = StremioUser(id = "user-a"), traktConnected = true, traktCredentialsConfigured = true,
    )
    private val states = MutableStateFlow(connected)
    private var disconnectFails = false

    private var savedServer: RemoteServerConfig? = null

    private val account = object : AccountRepository by FakeVelvetDataClient().account {
        override fun observeAccountState(): Flow<AccountState> = states
        override suspend fun getRemoteServerConfig(): RemoteServerConfig? = savedServer
        override suspend fun setRemoteServerConfig(config: RemoteServerConfig) {
            savedServer = config
        }
        override suspend fun disconnectTrakt() {
            if (disconnectFails) throw CredentialsNotPersistedException("trakt_disconnect")
            states.value = states.value.copy(traktConnected = false)
        }
    }

    private class Nav : AccountNavigator {
        val opened = mutableListOf<String>()
        val said = mutableListOf<String>()
        var lastTextEntry: TextEntrySpec? = null
        override fun close(screen: KeyTarget) = Unit
        override fun openTab(tab: Tab) = Unit
        override fun openTextEntry(spec: TextEntrySpec) { lastTextEntry = spec }
        override fun openTraktConnect() = Unit
        override fun openAddons() { opened += "addons" }
        override fun openAbout() { opened += "about" }
        override fun openTraktLists() { opened += "lists" }
        override fun openTrackSettings() { opened += "tracks" }
        override fun accountChanged() = Unit
        override fun signedIn() = Unit
        override fun signOut() = Unit
        override fun serverChanged() = Unit
        override fun message(text: String) { said += text }
    }

    @Test
    fun whenRowsDisappearUnderTheFocusItMovesOntoTheLastRowAndOkStillWorks() = runTest {
        val nav = Nav()
        val state = SettingsState(account, nav, backgroundScope)
        runCurrent()
        assertEquals(9, state.rows.size)
        // Down to the last row, About and licenses.
        repeat(8) { state.onRemoteKey(RemoteKey.Down) }
        assertEquals(8, state.focus.index)

        // Trakt is disconnected, from this TV or elsewhere: the Trakt lists row goes.
        states.value = connected.copy(traktConnected = false)
        runCurrent()
        assertEquals(8, state.rows.size)

        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("focus is on the last row there is, which is still About", listOf("about"), nav.opened)
        assertEquals(7, state.focus.index)
    }

    @Test
    fun audioAndSubtitlesRowOpensTrackSettingsAndWorksWithoutAccount() = runTest {
        val nav = Nav()
        val demoSettings = SettingsState(account = null, nav = nav, scope = backgroundScope)
        runCurrent()
        assertEquals(listOf("Audio and subtitles", "About and licenses"), demoSettings.rows.map { it.label })
        demoSettings.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("tracks"), nav.opened)
    }

    @Test
    fun disconnectingTraktSaysWhatReallyHappened() = runTest {
        val nav = Nav()
        val state = SettingsState(account, nav, backgroundScope)
        runCurrent()
        // The fourth row is Trakt, with Disconnect.
        repeat(3) { state.onRemoteKey(RemoteKey.Down) }
        assertEquals("Disconnect", state.rows[state.focus.index].action)

        // The removal of the token cannot be written to disk: Trakt stays connected.
        disconnectFails = true
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("Could not disconnect Trakt"), nav.said)
        assertEquals("Disconnect", state.rows[state.focus.index].action)

        disconnectFails = false
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("Could not disconnect Trakt", "Trakt disconnected"), nav.said)
    }

    @Test
    fun nineConnectedSettingsRowsScrollWithinThe1080pViewport() = runTest {
        val nav = Nav()
        val state = SettingsState(account, nav, backgroundScope)
        runCurrent()
        assertEquals(9, state.rows.size)
        assertEquals("About and licenses", state.rows.last().label)
        assertEquals(0, state.listState.firstVisibleItemIndex)
        // Top offset (190) + heading (50) + visible rows (SETTINGS_VISIBLE * 114) must fit inside 1080 px.
        org.junit.Assert.assertTrue(
            "Settings list viewport must fit inside 1080p",
            190 + 50 + SETTINGS_VISIBLE * 114 <= 1080,
        )
        repeat(8) { state.onRemoteKey(RemoteKey.Down) }
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("about"), nav.opened)
    }

    @Test
    fun doubledServerAddressSchemeIsNormalizedOrRefusedAndValidAddressStillSaves() = runTest {
        val nav = Nav()
        val state = SettingsState(account, nav, backgroundScope)
        runCurrent()
        // Row 1 is "Streaming server".
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        val spec = requireNotNull(nav.lastTextEntry)

        // Typing a full http:// address after the prefilled http:// must not save http://http//host:port.
        spec.onDone("http://http://198.51.100.10:11470")
        runCurrent()
        assertEquals("http://198.51.100.10:11470", savedServer?.baseUrl)
        assertEquals("http://198.51.100.10:11470", state.serverUrl)

        // Typing an https:// address after prefilled http:// keeps https://.
        spec.onDone("http://https://198.51.100.10:11470")
        runCurrent()
        assertEquals("https://198.51.100.10:11470", savedServer?.baseUrl)

        // Repeated scheme with no host or non-http inner scheme is refused.
        nav.said.clear()
        spec.onDone("http://http://")
        spec.onDone("http://ftp://198.51.100.10:11470")
        runCurrent()
        assertEquals(
            listOf("That is not a valid http or https address", "That is not a valid http or https address"),
            nav.said,
        )

        // A normal valid address still saves.
        spec.onDone("http://198.51.100.11:11470")
        runCurrent()
        assertEquals("http://198.51.100.11:11470", savedServer?.baseUrl)
    }
}
