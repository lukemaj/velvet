package com.velvet.feature.account

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.velvet.core.data.AccountRepository
import com.velvet.core.model.AccountState
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.TraktClientCredentials
import com.velvet.feature.api.InMemoryLibraryCatalogsRepository
import com.velvet.feature.api.InMemoryTrackPreferencesRepository
import com.velvet.feature.api.LibraryCatalogsRepository
import com.velvet.feature.api.TrackPreferencesRepository
import com.velvet.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal const val ROWS = "rows"

class SettingRow(val label: String, val value: String, val action: String, val run: () -> Unit)

fun serverStatus(reachable: Boolean, httpStatus: Int?, cacheSizeBytes: Long?): String = when {
    reachable && cacheSizeBytes != null -> "Connected. Cache ${cacheSizeBytes / 1_073_741_824} GB"
    reachable -> "Connected"
    httpStatus != null -> "The server answered with HTTP $httpStatus"
    else -> "No answer. Check the address and that the server is running"
}

class SettingsState(
    private val account: AccountRepository?,
    private val nav: AccountNavigator,
    private val scope: CoroutineScope,
    private val trackPreferences: TrackPreferencesRepository = InMemoryTrackPreferencesRepository(),
    private val libraryCatalogs: LibraryCatalogsRepository = InMemoryLibraryCatalogsRepository(),
) : KeyTarget {
    var state by mutableStateOf(AccountState())
        private set
    var serverUrl by mutableStateOf<String?>(null)
        private set
    var serverStatus by mutableStateOf("")
        private set
    var trackPrefs by mutableStateOf(trackPreferences.preferences.value)
        private set
    var chosenCatalogs by mutableIntStateOf(0)
        private set
    val listState = LazyListState()

    val rows: List<SettingRow>
        get() = if (account == null) {
            listOf(
                SettingRow("Audio and subtitles", LanguageCatalog.summary(trackPrefs), "Edit") { nav.openTrackSettings() },
                SettingRow("Library", librarySummary(chosenCatalogs), "Choose") { nav.openLibraryCatalogs() },
                SettingRow("About and licenses", "Velvet is free software under GPL-3.0", "Open") { nav.openAbout() },
            )
        } else {
            listOfNotNull(
                SettingRow("Stremio account", state.stremioUser?.email ?: if (state.stremioSignedIn) "Signed in" else "Not signed in", "Sign out") { confirmSignOut() },
                SettingRow("Streaming server", serverUrl ?: "Not set. Sources that need it cannot play", "Change") { editServer() },
                SettingRow("Test connection", serverStatus.ifEmpty { "Checks that Velvet can reach the streaming server" }, "Test") { testServer() },
                when {
                    state.traktConnected -> SettingRow("Trakt", "Connected. Plays are scrobbled and the watchlist syncs", "Disconnect") { disconnectTrakt() }
                    state.traktCredentialsConfigured -> SettingRow("Trakt", "Disconnected. Connect using your saved app keys", "Connect") { nav.openTraktConnect() }
                    else -> SettingRow("Trakt", "Needs the client ID and secret of your own Trakt API app", "Set up") { enterTraktKeys() }
                },
                SettingRow("Trakt app keys", "Replace the client ID and secret", "Change") { enterTraktKeys() }.takeIf { state.traktCredentialsConfigured },
                SettingRow("Trakt lists on Home", "Choose which of your personal lists become rows", "Choose") { nav.openTraktLists() }.takeIf { state.traktConnected },
                if (state.tmdbKeyConfigured) SettingRow("TMDB", "Key saved. Cast in the player shows photos, roles and guest stars", "Change") { tmdbKeyMenu() }
                else SettingRow("TMDB", "Optional. Your own TMDB key adds photos and guest stars to Cast in the player", "Add key") { enterTmdbKey() },
                SettingRow("Audio and subtitles", LanguageCatalog.summary(trackPrefs), "Edit") { nav.openTrackSettings() },
                SettingRow("Library", librarySummary(chosenCatalogs), "Choose") { nav.openLibraryCatalogs() },
                SettingRow("Addons", "${state.installedAddonsCount} from your Stremio account", "View") { nav.openAddons() },
                SettingRow("About and licenses", "Velvet is free software under GPL-3.0", "Open") { nav.openAbout() },
            )
        }

    val menu: MenuHost = MenuHost { focus }

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            menu.zone,
            railZone(Tab.Settings, { focus }, { ROWS }) { nav.openTab(it) },
            Zone(ROWS, count = { rows.size }, columns = 1, neighbors = { if (it == RemoteKey.Left) listOf(TABS_ZONE) else emptyList() }, onAct = { rows.getOrNull(it)?.run?.invoke() }),
        ),
        start = ROWS,
    )

    init {
        if (account != null) {
            scope.launch {
                account.observeAccountState().collect {
                    state = it
                    if (focus.zoneId == ROWS && focus.index > rows.lastIndex) focus.focus(ROWS, rows.lastIndex)
                }
            }
            scope.launch { serverUrl = runCatching { account.getRemoteServerConfig()?.baseUrl }.getOrNull() }
        }
        scope.launch { trackPreferences.preferences.collect { trackPrefs = it } }
        scope.launch { libraryCatalogs.catalogs.collect { all -> chosenCatalogs = all.count { it.chosen } } }
    }

    private fun confirmSignOut() = menu.open(
        MenuModel("Sign out of this TV?", listOf(MenuItem("Cancel"), MenuItem("Sign out", "Removes your library and addons from this TV")), selected = 0) {
            if (it == 1) nav.signOut()
        },
    )

    private fun editServer() {
        val repo = account ?: return
        nav.openTextEntry(
            TextEntrySpec("Streaming server address", "The address of your Stremio streaming server, for example http://server.local:11470", serverUrl ?: "http://", TextEntrySpec.Kind.Url) { text ->
                val config = parseServerAddress(text)
                if (config == null) nav.message("That is not a valid http or https address")
                else scope.launch {
                    if (runCatching { repo.setRemoteServerConfig(config) }.isFailure) return@launch nav.message("The server address could not be saved")
                    serverUrl = config.baseUrl; nav.serverChanged(); testServer()
                }
            },
        )
    }

    private fun testServer() {
        val repo = account ?: return
        scope.launch {
            val config = runCatching { repo.getRemoteServerConfig() }.getOrElse { serverStatus = "The saved address could not be read"; return@launch }
            if (config == null) { serverStatus = "Set the server address first"; return@launch }
            serverStatus = "Testing…"
            val health = runCatching { repo.probeRemoteServer(config) }.getOrNull()
            serverStatus = serverStatus(health?.reachable == true, health?.httpStatus, health?.cacheSizeBytes)
        }
    }

    private fun enterTraktKeys() {
        val repo = account ?: return
        nav.openTextEntry(
            TextEntrySpec("Trakt client ID", "From your own app at trakt.tv/oauth/applications. Velvet ships no shared key.") { id ->
                nav.openTextEntry(
                    TextEntrySpec("Trakt client secret", "From the same Trakt app", kind = TextEntrySpec.Kind.Password) { secret ->
                        scope.launch {
                            val saved = runCatching { repo.configureTraktCredentials(TraktClientCredentials(id, secret)) }.isSuccess
                            if (saved) nav.openTraktConnect() else nav.message("Those Trakt keys could not be saved")
                        }
                    },
                )
            },
        )
    }

    private fun enterTmdbKey() {
        val repo = account ?: return
        nav.openTextEntry(
            TextEntrySpec("TMDB key", "An API key or read access token from themoviedb.org/settings/api. Velvet ships no shared key.", kind = TextEntrySpec.Kind.Password) { key ->
                if (key.isBlank()) return@TextEntrySpec nav.message("No key entered. The saved TMDB key is unchanged")
                scope.launch {
                    val saved = runCatching { repo.setTmdbApiKey(key) }.isSuccess
                    nav.message(if (saved) "TMDB key saved" else "The TMDB key could not be saved")
                }
            },
        )
    }

    private fun tmdbKeyMenu() = menu.open(
        MenuModel("TMDB key", listOf(MenuItem("Replace the key"), MenuItem("Remove the key", "Cast shows names from your addons only")), selected = 0) { choice ->
            when (choice) {
                0 -> enterTmdbKey()
                1 -> account?.let { repo ->
                    scope.launch {
                        val removed = runCatching { repo.clearTmdbApiKey() }.isSuccess
                        nav.message(if (removed) "TMDB key removed" else "The TMDB key could not be removed")
                    }
                }
            }
        },
    )

    private fun disconnectTrakt() {
        val repo = account ?: return
        scope.launch {
            val done = runCatching { repo.disconnectTrakt() }.isSuccess
            nav.message(if (done) "Trakt disconnected" else "Could not disconnect Trakt")
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            if (!menu.isOpen) return focus.backTowardsRail { false }
            menu.close(); return true
        }
        return focus.handle(key)
    }
}

internal const val SETTINGS_VISIBLE = 7
internal const val SETTINGS_LIST_ROW_WIDTH_PX = 1240
internal const val SETTINGS_LIST_FOCUS_SCALE = 1.02f
internal const val SETTINGS_LIST_HORIZONTAL_PADDING_PX = 16
internal const val SETTINGS_LIST_VERTICAL_PADDING_PX = 4
internal const val SETTINGS_LIST_TEST_TAG = "settings_list"
internal const val SETTINGS_MENU_SCRIM_TEST_TAG = "settings_menu_scrim"

@Composable
fun SettingsScreen(state: SettingsState, modifier: Modifier = Modifier) =
    SettingsListLayout("Settings", state.rows, state.focus, state.listState, modifier, menu = state.menu, start = RAIL_CLEAR) { SideRail(Tab.Settings, state.focus) }

private val REPEATED_HTTP_SCHEME = Regex("^(?:https?://)(?=https?://)", RegexOption.IGNORE_CASE)
private val LEADING_HTTP_SCHEME = Regex("^https?://", RegexOption.IGNORE_CASE)

internal fun parseServerAddress(raw: String): RemoteServerConfig? {
    var cleaned = raw.trim()
    while (REPEATED_HTTP_SCHEME.containsMatchIn(cleaned)) cleaned = cleaned.replaceFirst(LEADING_HTTP_SCHEME, "")
    if (cleaned.substringAfter("://", "").contains("://")) return null
    return RemoteServerConfig.parse(cleaned).getOrNull()
}
