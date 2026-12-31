package com.velvet.feature.account

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import com.velvet.core.data.AccountRepository
import com.velvet.core.data.WatchlistRepository
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.PersonalList
import com.velvet.core.stremio.TraktDevicePollResult
import com.velvet.feature.api.LibraryCatalog
import com.velvet.feature.api.LibraryCatalogsRepository
import com.velvet.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

fun addonSummary(addon: AddonDescriptor): String {
    val m = addon.manifest
    val provides = m.resources.map { it.name }.distinct().joinToString(", ")
    return listOf("v${m.version}", m.types.joinToString(", "), provides).filter { it.isNotBlank() }.joinToString(" · ")
}

class AddonsState(account: AccountRepository, private val nav: AccountNavigator, scope: CoroutineScope) : KeyTarget {
    var addons by mutableStateOf<List<AddonDescriptor>>(emptyList())
        private set
    val listState = LazyListState()

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            railZone(Tab.Addons, { focus }, { ROWS }) { nav.openTab(it) },
            Zone(ROWS, count = { addons.size }, columns = 1, neighbors = { if (it == RemoteKey.Left) listOf(TABS_ZONE) else emptyList() }),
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

    override fun onRemoteKey(key: RemoteKey): Boolean = if (key == RemoteKey.Back) focus.backTowardsRail { false } else focus.handle(key)
}

@Composable
fun AddonsScreen(state: AddonsState, modifier: Modifier = Modifier) = SettingsListLayout(
    title = if (state.addons.isEmpty()) "No addons on this account" else "Addons from your Stremio account",
    rows = state.addons.map { SettingRow(it.manifest.name, addonSummary(it), "") {} },
    focus = state.focus, listState = state.listState, modifier = modifier, start = RAIL_CLEAR,
) { SideRail(Tab.Addons, state.focus) }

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
            if (device == null) { status = "Trakt did not accept the app keys. Go back and set them up again."; return@launch }
            userCode = device.userCode; url = device.verificationUrl.substringAfter("://"); status = "Waiting for you to approve"
            var waitMs = device.intervalSec.coerceAtLeast(1) * 1000L
            while (true) {
                delay(waitMs)
                when (runCatching { account.pollTraktDeviceAuth(device.deviceCode) }.getOrNull()) {
                    is TraktDevicePollResult.Authorized -> { nav.accountChanged(); nav.message("Trakt connected"); return@launch nav.close(this@TraktConnectState) }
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

class AboutState(val version: String) : KeyTarget {
    override fun onRemoteKey(key: RemoteKey): Boolean = key != RemoteKey.Back
}

internal const val TMDB_NOTICE = "TMDB"

private val NOTICES = listOf(
    "Velvet" to "Free software under the GNU General Public License 3.0. Source: github.com/lukemaj/velvet",
    "Playback" to "AndroidX Media3 (Apache 2.0) with the Jellyfin FFmpeg audio decoder build. FFmpeg is LGPL 2.1 or later; its source is linked from the Velvet repository.",
    "Interface" to "Jetpack Compose and Coil (Apache 2.0). Fonts: Inter, Fraunces, Bebas Neue, Unbounded and Plus Jakarta Sans, under the SIL Open Font License 1.1.",
    "Catalogs and artwork" to "Titles, posters and streams come from the addons on your Stremio account. Velvet is not affiliated with Stremio or Trakt and bundles no content.",
    "Trakt" to "Optional. Uses the keys of your own Trakt API app; Velvet ships none.",
    TMDB_NOTICE to "Optional. Cast photos, roles and guest stars use your own TMDB key; Velvet ships none. This product uses the TMDB API but is not endorsed or certified by TMDB.",
)

@Composable
fun AboutScreen(state: AboutState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(Modifier.padding(start = 80.px, top = 132.px).width(1500.px)) {
            VText("About Velvet", 76, weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
            VText("Version ${state.version}", 26, Modifier.padding(top = 10.px), color = VelvetColors.Dim, maxLines = 1)
            NOTICES.forEach { (heading, text) ->
                if (heading == TMDB_NOTICE) {
                    Row(Modifier.padding(top = 34.px), verticalAlignment = Alignment.CenterVertically) {
                        VText(heading, 28, weight = 700, maxLines = 1)
                        Image(
                            painterResource(R.drawable.tmdb_logo), contentDescription = "TMDB logo",
                            modifier = Modifier.padding(start = 20.px).height(22.px).width((22 * 273.42f / 35.52f).px),
                        )
                    }
                } else {
                    VText(heading, 28, Modifier.padding(top = 34.px), weight = 700, maxLines = 1)
                }
                VText(text, 24, Modifier.padding(top = 8.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 3)
            }
        }
    }
}

class TraktListsState(private val watchlist: WatchlistRepository, private val nav: AccountNavigator, private val scope: CoroutineScope) : KeyTarget {
    var lists by mutableStateOf<List<PersonalList>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    val listState = LazyListState()

    val focus = ZoneFocus(listOf(Zone(ROWS, count = { lists.size }, columns = 1, onAct = { i -> lists.getOrNull(i)?.let(::toggle) })), start = ROWS)

    init {
        scope.launch {
            watchlist.observePersonalLists().flowOn(Dispatchers.IO).collect {
                val first = lists.isEmpty() && it.isNotEmpty()
                lists = it; loaded = true
                if (first) focus.focus(ROWS, 0)
            }
        }
    }

    private fun toggle(list: PersonalList) {
        scope.launch {
            if (runCatching { watchlist.setPersonalListEnabledOnHome(list.id, !list.enabledOnHome) }.isFailure) nav.message("That list could not be changed")
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = if (key == RemoteKey.Back) false else focus.handle(key)
}

fun listSummary(list: PersonalList): String =
    "${if (list.itemCount == 1) "1 title" else "${list.itemCount} titles"} · ${if (list.enabledOnHome) "Shown on Home" else "Not on Home"}"

@Composable
fun TraktListsScreen(state: TraktListsState, modifier: Modifier = Modifier) {
    val sub = when {
        !state.loaded -> "Loading…"
        state.lists.isEmpty() -> "No personal lists on your Trakt account yet"
        else -> "Each list you switch on becomes a row on Home"
    }
    SettingsListLayout(
        "Trakt lists on Home",
        state.lists.map { SettingRow(it.name, listSummary(it), if (it.enabledOnHome) "On" else "Off") {} },
        state.focus, state.listState, modifier, subtitle = sub, topPadding = 132, titleSize = 36,
    )
}

fun librarySummary(chosen: Int): String = when (chosen) {
    0 -> "Shows your Stremio library. Choose addon catalogs to show instead"
    1 -> "Shows 1 addon catalog"
    else -> "Shows $chosen addon catalogs"
}

/** Settings' Library page: every movie and series catalog of the installed addons, each switched on or off. */
class LibraryCatalogsState(private val repository: LibraryCatalogsRepository, scope: CoroutineScope) : KeyTarget {
    /** Null until the addons' catalogs have been read. */
    var catalogs by mutableStateOf<List<LibraryCatalog>?>(null)
        private set
    val listState = LazyListState()

    val rows: List<SettingRow>
        get() = catalogs.orEmpty().map { c ->
            if (c.available) SettingRow(c.heading, c.addonName, if (c.chosen) "On" else "Off") { repository.setChosen(c.key, !c.chosen) }
            else SettingRow(c.heading, "${c.addonName}. Only answers a search or a similar request, so Library cannot show it", "Unavailable") {}
        }

    val focus = ZoneFocus(
        listOf(Zone(ROWS, count = { rows.size }, columns = 1, onAct = { rows.getOrNull(it)?.run?.invoke() })), start = ROWS,
    )

    init {
        scope.launch {
            repository.catalogs.collect {
                catalogs = it
                if (it.isNotEmpty() && focus.index > it.lastIndex) focus.focus(ROWS, it.lastIndex)
            }
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = if (key == RemoteKey.Back) false else focus.handle(key)
}

@Composable
fun LibraryCatalogsScreen(state: LibraryCatalogsState, modifier: Modifier = Modifier) {
    val catalogs = state.catalogs
    val sub = when {
        catalogs == null -> "Loading…"
        catalogs.isEmpty() -> "Your addons have no movie or series catalogs"
        else -> "Library shows the catalogs you switch on. With none on, it shows your Stremio library"
    }
    SettingsListLayout("Library", state.rows, state.focus, state.listState, modifier, subtitle = sub, topPadding = 132, titleSize = 36)
}
