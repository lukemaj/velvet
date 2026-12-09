package com.velvet.feature.account

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import com.velvet.core.data.AccountRepository
import com.velvet.core.data.WatchlistRepository
import com.velvet.core.model.PersonalList
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.stremio.TraktDevicePollResult
import com.velvet.ui.ColumnScroll
import com.velvet.ui.KeyTarget
import com.velvet.ui.ListRow
import com.velvet.ui.RemoteKey
import com.velvet.ui.TABS_ZONE
import com.velvet.ui.Tab
import com.velvet.ui.TopBar
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import com.velvet.ui.focusedState
import com.velvet.ui.px
import com.velvet.ui.zoneItem
import com.velvet.ui.tabsZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What an addon row says under its name. Never its address, which can carry account tokens. */
fun addonSummary(addon: AddonDescriptor): String {
    val m = addon.manifest
    val provides = m.resources.map { it.name }.distinct().joinToString(", ")
    return listOf("v${m.version}", m.types.joinToString(", "), provides).filter { it.isNotBlank() }.joinToString(" · ")
}

/** The addons installed on the Stremio account. Read-only: they are managed in Stremio. */
class AddonsState(account: AccountRepository, private val nav: AccountNavigator, scope: CoroutineScope) : KeyTarget {
    var addons by mutableStateOf<List<AddonDescriptor>>(emptyList())
        private set
    val listState = LazyListState()

    val focus = ZoneFocus(
        listOf(
            tabsZone(Tab.Addons, below = ROWS) { if (it != Tab.Addons) nav.openTab(it) },
            Zone(ROWS, count = { addons.size }, columns = 1, neighbors = { if (it == RemoteKey.Up) listOf(TABS_ZONE) else emptyList() }),
        ),
        start = TABS_ZONE,
    )

    init {
        scope.launch {
            account.observeInstalledAddons().flowOn(Dispatchers.IO).collect {
                val first = addons.isEmpty() && it.isNotEmpty()
                addons = it
                if (first) focus.focus(ROWS, 0)
            }
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = if (key == RemoteKey.Back) false else focus.handle(key)
}

private const val ADDONS_VISIBLE = 7

@Composable
fun AddonsScreen(state: AddonsState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(Modifier.padding(start = 60.px, top = 190.px).width(1240.px)) {
            VText(
                if (state.addons.isEmpty()) "No addons on this account" else "Addons from your Stremio account", 30,
                Modifier.padding(start = 20.px, bottom = 14.px), weight = 700, letterSpacingEm = -0.01f,
            )
            ColumnScroll(state.focus, ROWS, state.listState, pitch = 114, visible = ADDONS_VISIBLE)
            LazyColumn(Modifier.height((114 * ADDONS_VISIBLE).px), state = state.listState, userScrollEnabled = false) {
                items(state.addons.size) { i ->
                    val addon = state.addons[i]
                    val focused by state.focus.focusedState(ROWS, i)
                    ListRow(
                        focused, minHeight = 108, corner = 22, scale = 1.02f, paddingH = 22,
                        modifier = Modifier.padding(top = 6.px).height(108.px).zoneItem(state.focus, ROWS, i, "${addon.manifest.name}, ${addonSummary(addon)}"),
                    ) { ink, dim, _ ->
                        Column(Modifier.weight(1f)) {
                            VText(addon.manifest.name, 28, weight = 700, color = ink, maxLines = 1)
                            VText(addonSummary(addon), 22, Modifier.padding(top = 6.px), color = dim, maxLines = 1)
                        }
                    }
                }
            }
        }
        TopBar(Tab.Addons, state.focus)
    }
}

/** Trakt device sign-in: a code to type at a web address, then waiting for approval. */
class TraktConnectState(private val account: AccountRepository, private val nav: AccountNavigator, scope: CoroutineScope) : KeyTarget {
    var userCode by mutableStateOf<String?>(null)
        private set
    var url by mutableStateOf("trakt.tv/activate")
        private set
    var status by mutableStateOf("Asking Trakt for a code…")
        private set

    init {
        scope.launch {
            val device = runCatching { account.startTraktDeviceAuth() }.getOrNull()
            if (device == null) {
                status = "Trakt did not accept the app keys. Go back and set them up again."
                return@launch
            }
            userCode = device.userCode
            url = device.verificationUrl.substringAfter("://")
            status = "Waiting for you to approve"
            var waitMs = device.intervalSec.coerceAtLeast(1) * 1000L
            while (true) {
                delay(waitMs)
                when (runCatching { account.pollTraktDeviceAuth(device.deviceCode) }.getOrNull()) {
                    is TraktDevicePollResult.Authorized -> {
                        // Bring the Trakt watchlist and lists in now, not at the next start.
                        nav.accountChanged()
                        nav.message("Trakt connected")
                        return@launch nav.close(this@TraktConnectState)
                    }
                    TraktDevicePollResult.Pending, null -> Unit
                    TraktDevicePollResult.SlowDown -> waitMs += 1000L
                    TraktDevicePollResult.Expired -> { status = "The code expired. Go back and connect again."; userCode = null; return@launch }
                    TraktDevicePollResult.Denied -> { status = "The request was declined on Trakt."; userCode = null; return@launch }
                    TraktDevicePollResult.AlreadyUsed, TraktDevicePollResult.InvalidCode -> { status = "Trakt rejected the code. Go back and connect again."; userCode = null; return@launch }
                }
            }
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = key != RemoteKey.Back
}

@Composable
fun TraktConnectScreen(state: TraktConnectState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(Modifier.padding(start = 80.px, top = 250.px).width(1400.px)) {
            VText("Connect Trakt", 76, weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
            VText("1. On your phone or computer, open ${state.url}", 28, Modifier.padding(top = 44.px), weight = 600, maxLines = 1)
            VText("2. Enter this code:", 28, Modifier.padding(top = 14.px), weight = 600, maxLines = 1)
            VText(state.userCode ?: "········", 120, Modifier.padding(top = 20.px), weight = 700, letterSpacingEm = 0.1f, maxLines = 1, tabularNumbers = true)
            VText(state.status, 24, Modifier.padding(top = 30.px), color = VelvetColors.Dim, maxLines = 2, lineHeight = 1.4f)
        }
    }
}

/** About and licenses. Static text; Back leaves. */
class AboutState(val version: String) : KeyTarget {
    override fun onRemoteKey(key: RemoteKey): Boolean = key != RemoteKey.Back
}

private val NOTICES = listOf(
    "Velvet" to "Free software under the GNU General Public License 3.0. Source: github.com/lukemaj/velvet",
    "Playback" to "AndroidX Media3 (Apache 2.0) with the Jellyfin FFmpeg audio decoder build. FFmpeg is LGPL 2.1 or later; its source is linked from the Velvet repository.",
    "Interface" to "Jetpack Compose and Coil (Apache 2.0). Fonts: Inter, Fraunces, Bebas Neue, Unbounded and Plus Jakarta Sans, under the SIL Open Font License 1.1.",
    "Catalogs and artwork" to "Titles, posters and streams come from the addons on your Stremio account. Velvet is not affiliated with Stremio or Trakt and bundles no content.",
    "Trakt" to "Optional. Uses the keys of your own Trakt API app; Velvet ships none.",
)

@Composable
fun AboutScreen(state: AboutState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(Modifier.padding(start = 80.px, top = 132.px).width(1500.px)) {
            VText("About Velvet", 76, weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
            VText("Version ${state.version}", 26, Modifier.padding(top = 10.px), color = VelvetColors.Dim, maxLines = 1)
            NOTICES.forEach { (heading, text) ->
                VText(heading, 28, Modifier.padding(top = 34.px), weight = 700, maxLines = 1)
                VText(text, 24, Modifier.padding(top = 8.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 3)
            }
        }
    }
}

/** Which Trakt personal lists appear as rows on Home. OK switches a list on or off. */
class TraktListsState(private val watchlist: WatchlistRepository, private val nav: AccountNavigator, private val scope: CoroutineScope) : KeyTarget {
    var lists by mutableStateOf<List<PersonalList>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    val listState = LazyListState()

    val focus = ZoneFocus(
        listOf(Zone(ROWS, count = { lists.size }, columns = 1, onAct = { i -> lists.getOrNull(i)?.let(::toggle) })),
        start = ROWS,
    )

    init {
        scope.launch {
            watchlist.observePersonalLists().flowOn(Dispatchers.IO).collect {
                val first = lists.isEmpty() && it.isNotEmpty()
                lists = it
                loaded = true
                if (first) focus.focus(ROWS, 0)
            }
        }
    }

    private fun toggle(list: PersonalList) {
        scope.launch {
            val ok = runCatching { watchlist.setPersonalListEnabledOnHome(list.id, !list.enabledOnHome) }.isSuccess
            if (!ok) nav.message("That list could not be changed")
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = if (key == RemoteKey.Back) false else focus.handle(key)
}

/** What a list's row says about itself. */
fun listSummary(list: PersonalList): String =
    listOf(if (list.itemCount == 1) "1 title" else "${list.itemCount} titles", if (list.enabledOnHome) "Shown on Home" else "Not on Home").joinToString(" · ")

@Composable
fun TraktListsScreen(state: TraktListsState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(Modifier.padding(start = 60.px, top = 132.px).width(1240.px)) {
            VText("Trakt lists on Home", 36, Modifier.padding(start = 20.px), weight = 700, maxLines = 1)
            VText(
                when {
                    !state.loaded -> "Loading…"
                    state.lists.isEmpty() -> "No personal lists on your Trakt account yet"
                    else -> "Each list you switch on becomes a row on Home"
                },
                26, Modifier.padding(start = 20.px, top = 10.px, bottom = 18.px), color = VelvetColors.Dim, maxLines = 1,
            )
            ColumnScroll(state.focus, ROWS, state.listState, pitch = 114, visible = ADDONS_VISIBLE)
            LazyColumn(Modifier.height((114 * ADDONS_VISIBLE).px), state = state.listState, userScrollEnabled = false) {
                items(state.lists.size) { i ->
                    val list = state.lists[i]
                    val focused by state.focus.focusedState(ROWS, i)
                    ListRow(
                        focused, minHeight = 108, corner = 22, scale = 1.02f, paddingH = 22,
                        modifier = Modifier.padding(top = 6.px).height(108.px)
                            .zoneItem(state.focus, ROWS, i, list.name, if (list.enabledOnHome) "On" else "Off"),
                    ) { ink, dim, _ ->
                        Column(Modifier.weight(1f)) {
                            VText(list.name, 28, weight = 700, color = ink, maxLines = 1)
                            VText(listSummary(list), 22, Modifier.padding(top = 6.px), color = dim, maxLines = 1)
                        }
                        VText(if (list.enabledOnHome) "On" else "Off", 24, Modifier.padding(start = 20.px), weight = 600, color = dim, maxLines = 1)
                    }
                }
            }
        }
    }
}
