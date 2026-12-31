package com.velvet.feature.account

import com.velvet.core.data.AccountRepository
import com.velvet.core.data.CredentialsNotPersistedException
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.AccountState
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.feature.api.InMemoryLibraryCatalogsRepository
import com.velvet.feature.api.LibraryCatalog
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
        override fun openLibraryCatalogs() { opened += "library" }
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
        val about = state.rows.lastIndex
        assertEquals("About and licenses", state.rows[about].label)
        // Down to the last row, About and licenses.
        repeat(about) { state.onRemoteKey(RemoteKey.Down) }
        assertEquals(about, state.focus.index)

        // Trakt is disconnected, from this TV or elsewhere: the Trakt lists row goes.
        states.value = connected.copy(traktConnected = false)
        runCurrent()
        assertEquals(about, state.rows.size)

        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("focus is on the last row there is, which is still About", listOf("about"), nav.opened)
        assertEquals(about - 1, state.focus.index)
    }

    @Test
    fun audioAndSubtitlesRowOpensTrackSettingsAndWorksWithoutAccount() = runTest {
        val nav = Nav()
        val demoSettings = SettingsState(account = null, nav = nav, scope = backgroundScope)
        runCurrent()
        assertEquals(listOf("Audio and subtitles", "Library", "About and licenses"), demoSettings.rows.map { it.label })
        demoSettings.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("tracks"), nav.opened)
    }

    @Test
    fun libraryRowSaysWhatLibraryShowsAndOpensItsPage() = runTest {
        val nav = Nav()
        val catalogs = InMemoryLibraryCatalogsRepository(listOf(LibraryCatalog("a", "Films · Movies", "Shelf"), LibraryCatalog("b", "Shows · Series", "Shelf")))
        val state = SettingsState(account, nav, backgroundScope, libraryCatalogs = catalogs)
        runCurrent()
        val row = state.rows.indexOfFirst { it.label == "Library" }
        assertEquals("Shows your Stremio library. Choose addon catalogs to show instead", state.rows[row].value)
        catalogs.setChosen("a", true)
        runCurrent()
        assertEquals("Shows 1 addon catalog", state.rows[row].value)
        catalogs.setChosen("b", true)
        runCurrent()
        assertEquals("Shows 2 addon catalogs", state.rows[row].value)

        repeat(row) { state.onRemoteKey(RemoteKey.Down) }
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("library"), nav.opened)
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
    fun connectedSettingsRowsScrollWithinThe1080pViewport() = runTest {
        val nav = Nav()
        val state = SettingsState(account, nav, backgroundScope)
        runCurrent()
        org.junit.Assert.assertTrue("more rows than fit on screen", state.rows.size > SETTINGS_VISIBLE)
        assertEquals("About and licenses", state.rows.last().label)
        assertEquals(0, state.listState.firstVisibleItemIndex)
        // Top offset (190) + heading (50) + visible rows (SETTINGS_VISIBLE * 114) must fit inside 1080 px.
        org.junit.Assert.assertTrue(
            "Settings list viewport must fit inside 1080p",
            190 + 50 + SETTINGS_VISIBLE * 114 <= 1080,
        )
        repeat(state.rows.lastIndex) { state.onRemoteKey(RemoteKey.Down) }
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

    @Test
    fun tmdbRowSavesTheViewersOwnKeyAndOffersRemovalOnceSaved() = runTest {
        val saved = mutableListOf<String?>()
        val withTmdb = object : AccountRepository by account {
            override suspend fun setTmdbApiKey(key: String) {
                saved += key
                states.value = states.value.copy(tmdbKeyConfigured = true)
            }
            override suspend fun clearTmdbApiKey() {
                saved += null
                states.value = states.value.copy(tmdbKeyConfigured = false)
            }
        }
        val nav = Nav()
        val state = SettingsState(withTmdb, nav, backgroundScope)
        runCurrent()
        val row = state.rows.indexOfFirst { it.label == "TMDB" }
        assertEquals("Add key", state.rows[row].action)
        repeat(row) { state.onRemoteKey(RemoteKey.Down) }
        state.onRemoteKey(RemoteKey.Enter)
        val spec = requireNotNull(nav.lastTextEntry)
        assertEquals(TextEntrySpec.Kind.Password, spec.kind)
        spec.onDone("0123456789abcdef0123456789abcdef")
        runCurrent()
        assertEquals(listOf<String?>("0123456789abcdef0123456789abcdef"), saved)
        assertEquals("Change", state.rows[row].action)

        // Replace, then submit only spaces: the saved key is left alone.
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Enter)
        requireNotNull(nav.lastTextEntry).onDone("   ")
        runCurrent()
        assertEquals(listOf<String?>("0123456789abcdef0123456789abcdef"), saved)
        assertEquals("Change", state.rows[row].action)

        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("Replace the key", "Remove the key"), state.menu.menu?.items?.map { it.label })
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf<String?>("0123456789abcdef0123456789abcdef", null), saved)
        assertEquals("Add key", state.rows[row].action)
        assertEquals(listOf("TMDB key saved", "No key entered. The saved TMDB key is unchanged", "TMDB key removed"), nav.said)
    }
}
