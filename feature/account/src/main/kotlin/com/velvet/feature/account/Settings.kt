package com.velvet.feature.account

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import com.velvet.core.data.AccountRepository
import com.velvet.core.model.AccountState
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.feature.api.InMemoryTrackPreferencesRepository
import com.velvet.feature.api.TrackPreferencesRepository
import com.velvet.ui.ColumnScroll
import com.velvet.ui.KeyTarget
import com.velvet.ui.ListRow
import com.velvet.ui.MenuHost
import com.velvet.ui.MenuItem
import com.velvet.ui.MenuModel
import com.velvet.ui.PopupMenu
import com.velvet.ui.RemoteKey
import com.velvet.ui.TABS_ZONE
import com.velvet.ui.Tab
import com.velvet.ui.TopBar
import com.velvet.ui.VText
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import com.velvet.ui.focusedState
import com.velvet.ui.px
import com.velvet.ui.zoneItem
import com.velvet.ui.tabsZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal const val ROWS = "rows"

/** One line of Settings: what it is, its current value, and what OK does. */
class SettingRow(val label: String, val value: String, val action: String, val run: () -> Unit)

/** How a server probe reads to the viewer. Never includes the address. */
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
) : KeyTarget {
    var state by mutableStateOf(AccountState())
        private set
    var serverUrl by mutableStateOf<String?>(null)
        private set
    var serverStatus by mutableStateOf("")
        private set
    var trackPrefs by mutableStateOf(trackPreferences.preferences.value)
        private set
    val listState = LazyListState()

    val rows: List<SettingRow>
        get() = if (account == null) {
            listOf(
                SettingRow("Audio and subtitles", LanguageCatalog.summary(trackPrefs), "Edit") { nav.openTrackSettings() },
                SettingRow("About and licenses", "Velvet is free software under GPL-3.0", "Open") { nav.openAbout() },
            )
        } else {
            listOf(
                SettingRow("Stremio account", state.stremioUser?.email ?: if (state.stremioSignedIn) "Signed in" else "Not signed in", "Sign out") { confirmSignOut() },
                SettingRow("Streaming server", serverUrl ?: "Not set. Sources that need it cannot play", "Change") { editServer() },
                SettingRow("Test connection", serverStatus.ifEmpty { "Checks that Velvet can reach the streaming server" }, "Test") { testServer() },
                when {
                    state.traktConnected -> SettingRow("Trakt", "Connected. Plays are scrobbled and the watchlist syncs", "Disconnect") { disconnectTrakt() }
                    state.traktCredentialsConfigured -> SettingRow("Trakt", "App keys saved. Not connected yet", "Connect") { nav.openTraktConnect() }
                    else -> SettingRow("Trakt", "Needs the client ID and secret of your own Trakt API app", "Set up") { enterTraktKeys() }
                },
            ) + listOfNotNull(
                // Saved keys can be wrong; they stay changeable whether or not a connection worked.
                SettingRow("Trakt app keys", "Replace the client ID and secret", "Change") { enterTraktKeys() }.takeIf { state.traktCredentialsConfigured },
                SettingRow("Trakt lists on Home", "Choose which of your personal lists become rows", "Choose") { nav.openTraktLists() }.takeIf { state.traktConnected },
            ) + listOf(
                SettingRow("Audio and subtitles", LanguageCatalog.summary(trackPrefs), "Edit") { nav.openTrackSettings() },
                SettingRow("Addons", "${state.installedAddonsCount} from your Stremio account", "View") { nav.openAddons() },
                SettingRow("About and licenses", "Velvet is free software under GPL-3.0", "Open") { nav.openAbout() },
            )
        }

    // Declared before `focus`; it only asks for focus once a menu opens.
    val menu: MenuHost = MenuHost { focus }

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            menu.zone,
            tabsZone(Tab.Settings, below = ROWS) { if (it != Tab.Settings) nav.openTab(it) },
            Zone(ROWS, count = { rows.size }, columns = 1, neighbors = { if (it == RemoteKey.Up) listOf(TABS_ZONE) else emptyList() }, onAct = { rows.getOrNull(it)?.run?.invoke() }),
        ),
        start = ROWS,
    )

    init {
        if (account != null) {
            scope.launch {
                account.observeAccountState().collect {
                    state = it
                    // Rows come and go with the account's state (Trakt connected or not). Focus
                    // that pointed past the last row moves onto it.
                    if (focus.zoneId == ROWS && focus.index > rows.lastIndex) focus.focus(ROWS, rows.lastIndex)
                }
            }
            scope.launch { serverUrl = runCatching { account.getRemoteServerConfig()?.baseUrl }.getOrNull() }
        }
        scope.launch {
            trackPreferences.preferences.collect { trackPrefs = it }
        }
    }

    /** Signing out removes the account's data from this TV, so it asks first. Cancel is the default. */
    private fun confirmSignOut() {
        menu.open(
            MenuModel(
                "Sign out of this TV?",
                listOf(MenuItem("Cancel"), MenuItem("Sign out", "Removes your library and addons from this TV")),
                selected = 0,
            ) { if (it == 1) signOut() },
        )
    }

    // The app owns the whole of it: the record, Trakt, the account, the wipe.
    private fun signOut() = nav.signOut()

    private fun editServer() {
        val repo = account ?: return
        nav.openTextEntry(
            TextEntrySpec(
                "Streaming server address", "The address of your Stremio streaming server, for example http://server.local:11470",
                initial = serverUrl ?: "http://", kind = TextEntrySpec.Kind.Url,
            ) { text ->
                val config = parseServerAddress(text)
                if (config == null) {
                    nav.message("That is not a valid http or https address")
                } else {
                    scope.launch {
                        if (runCatching { repo.setRemoteServerConfig(config) }.isFailure) {
                            return@launch nav.message("The server address could not be saved")
                        }
                        serverUrl = config.baseUrl
                        nav.serverChanged()
                        testServer()
                    }
                }
            },
        )
    }

    private fun testServer() {
        val repo = account ?: return
        scope.launch {
            val config = runCatching { repo.getRemoteServerConfig() }.getOrElse {
                serverStatus = "The saved address could not be read"
                return@launch
            }
            if (config == null) {
                serverStatus = "Set the server address first"
                return@launch
            }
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

    private fun disconnectTrakt() {
        val repo = account ?: return
        scope.launch {
            // Only what really happened is announced: a disconnect that could not be written
            // down leaves Trakt connected.
            val done = runCatching { repo.disconnectTrakt() }.isSuccess
            nav.message(if (done) "Trakt disconnected" else "Could not disconnect Trakt")
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            if (!menu.isOpen) return false
            menu.close()
            return true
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
fun SettingsScreen(state: SettingsState, modifier: Modifier = Modifier) {
    val rows = state.rows
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(
            Modifier
                .padding(start = (60 - SETTINGS_LIST_HORIZONTAL_PADDING_PX).px, top = 190.px)
                .width((SETTINGS_LIST_ROW_WIDTH_PX + SETTINGS_LIST_HORIZONTAL_PADDING_PX * 2).px),
        ) {
            VText(
                "Settings", 30,
                Modifier.padding(start = (20 + SETTINGS_LIST_HORIZONTAL_PADDING_PX).px, bottom = 14.px),
                weight = 700, letterSpacingEm = -0.01f,
            )
            ColumnScroll(state.focus, ROWS, state.listState, pitch = 114, visible = SETTINGS_VISIBLE)
            LazyColumn(
                Modifier
                    .height((114 * SETTINGS_VISIBLE + SETTINGS_LIST_VERTICAL_PADDING_PX * 2).px)
                    .testTag(SETTINGS_LIST_TEST_TAG),
                state = state.listState,
                contentPadding = PaddingValues(
                    horizontal = SETTINGS_LIST_HORIZONTAL_PADDING_PX.px,
                    vertical = SETTINGS_LIST_VERTICAL_PADDING_PX.px,
                ),
                userScrollEnabled = false,
            ) {
                items(rows.size) { i ->
                    val row = rows[i]
                    val focused by state.focus.focusedState(ROWS, i)
                    ListRow(
                        focused, minHeight = 108, corner = 22, scale = SETTINGS_LIST_FOCUS_SCALE, paddingH = 22,
                        modifier = Modifier.padding(top = 6.px).height(108.px).zoneItem(state.focus, ROWS, i, "${row.label}, ${row.action}", row.value),
                    ) { ink, dim, _ ->
                        Column(Modifier.weight(1f)) {
                            VText(row.label, 28, weight = 700, color = ink, maxLines = 1)
                            VText(row.value, 22, Modifier.padding(top = 6.px), color = dim, maxLines = 1)
                        }
                        VText(row.action, 24, Modifier.padding(start = 20.px), weight = 600, color = dim, maxLines = 1)
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = state.menu.isOpen,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .testTag(SETTINGS_MENU_SCRIM_TEST_TAG)
                    .drawBehind { drawRect(Color.Black.copy(alpha = 0.78f)) },
            )
        }
        PopupMenu(state.menu, state.focus, width = 760, Modifier.align(Alignment.TopStart).padding(start = 580.px, top = 240.px))
        TopBar(Tab.Settings, state.focus)
    }
}

private val REPEATED_HTTP_SCHEME = Regex("^(?:https?://)(?=https?://)", RegexOption.IGNORE_CASE)
private val LEADING_HTTP_SCHEME = Regex("^https?://", RegexOption.IGNORE_CASE)

internal fun parseServerAddress(raw: String): RemoteServerConfig? {
    var cleaned = raw.trim()
    while (REPEATED_HTTP_SCHEME.containsMatchIn(cleaned)) {
        cleaned = cleaned.replaceFirst(LEADING_HTTP_SCHEME, "")
    }
    if (cleaned.substringAfter("://", "").contains("://")) return null
    return RemoteServerConfig.parse(cleaned).getOrNull()
}
