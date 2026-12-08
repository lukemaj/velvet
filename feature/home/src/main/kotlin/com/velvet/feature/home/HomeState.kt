package com.velvet.feature.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.VelvetData
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.TABS_ZONE
import com.velvet.ui.Tab
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import com.velvet.ui.tabsZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Where Home sends the viewer. */
interface HomeNavigator {
    fun openDetails(titleId: String)
    fun play(title: Title)
    fun openTab(tab: Tab)
}

internal const val HERO = "hero"
internal fun rowZone(rowId: String) = "row:$rowId"

/** Home as state: the hero's featured title, the rows, and where focus is. */
class HomeState(
    private val data: VelvetData,
    private val nav: HomeNavigator,
    scope: CoroutineScope,
) : KeyTarget {
    var featured by mutableStateOf<List<Title>>(emptyList())
        private set
    var featuredIndex by mutableIntStateOf(0)
        private set
    var rows by mutableStateOf<List<HomeRow>>(emptyList())
        private set

    val focus = ZoneFocus(zones(emptyList()), start = HERO)
    private val rowStates = HashMap<String, LazyListState>()
    fun rowState(rowId: String): LazyListState = rowStates.getOrPut(rowId) { LazyListState() }

    val currentFeatured: Title? get() = featured.getOrNull(featuredIndex)

    /** Index of the focused row, or -1 while focus is on the hero or the tabs. */
    val focusedRow: Int
        get() {
            val zone = focus.zoneId
            return if (zone.startsWith("row:")) rows.indexOfFirst { rowZone(it.id) == zone } else -1
        }

    init {
        scope.launch { data.home.featured.collect { featured = it; featuredIndex = featuredIndex.coerceIn(0, maxOf(0, it.size - 1)) } }
        scope.launch {
            data.home.rows.collect {
                rows = it
                focus.setZones(zones(it), fallback = HERO)
            }
        }
    }

    private fun zones(rows: List<HomeRow>): List<Zone> = buildList {
        add(tabsZone(Tab.Home, below = HERO) { if (it != Tab.Home) nav.openTab(it) })
        add(
            Zone(
                HERO, count = { if (featured.isEmpty()) 0 else 3 },
                neighbors = {
                    when (it) {
                        RemoteKey.Up -> listOf(TABS_ZONE)
                        RemoteKey.Down -> rows.firstOrNull()?.let { r -> listOf(rowZone(r.id)) }.orEmpty()
                        else -> emptyList()
                    }
                },
                onEdge = { key ->
                    when (key) {
                        RemoteKey.Left -> { feature(-1); true }
                        RemoteKey.Right -> { feature(1); true }
                        else -> false
                    }
                },
                onAct = { i ->
                    val t = currentFeatured ?: return@Zone
                    when (i) {
                        0 -> nav.play(t)
                        1 -> data.watchState.setOnWatchlist(t.id, t.id !in data.watchState.watchlist.value)
                        else -> nav.openDetails(t.id)
                    }
                },
            ),
        )
        rows.forEachIndexed { i, row ->
            add(
                Zone(
                    rowZone(row.id), count = { row.size },
                    neighbors = {
                        when (it) {
                            RemoteKey.Up -> listOf(if (i == 0) HERO else rowZone(rows[i - 1].id))
                            RemoteKey.Down -> rows.getOrNull(i + 1)?.let { r -> listOf(rowZone(r.id)) }.orEmpty()
                            else -> emptyList()
                        }
                    },
                    onAct = { n -> row.titleAt(n)?.let { nav.openDetails(it.id) } },
                ),
            )
        }
    }

    private fun feature(step: Int) {
        if (featured.isEmpty()) return
        featuredIndex = (featuredIndex + step + featured.size) % featured.size
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            // Back climbs to the hero before it leaves the app.
            if (focus.zoneId == HERO) return false
            focus.focus(HERO)
            return true
        }
        return focus.handle(key)
    }
}

internal val HomeRow.size: Int
    get() = when (this) {
        is HomeRow.ContinueWatching -> items.size
        is HomeRow.Posters -> items.size
    }

internal fun HomeRow.titleAt(i: Int): Title? = when (this) {
    is HomeRow.ContinueWatching -> items.getOrNull(i)?.title
    is HomeRow.Posters -> items.getOrNull(i)
}

/** Row tops on the page, in design pixels: 302 for a landscape row, 372 for posters. */
internal fun rowTops(rows: List<HomeRow>): IntArray {
    val tops = IntArray(rows.size)
    var y = 576
    rows.forEachIndexed { i, row ->
        tops[i] = y
        y += if (row is HomeRow.ContinueWatching) 302 else 372
    }
    return tops
}

internal fun logoSize(title: Title): Float = when {
    title.name.length <= 12 -> 128f
    title.name.length <= 18 -> 100f
    else -> 84f
}

internal fun heroMeta(title: Title, tail: String): String =
    (listOf(title.kind.label) + title.genres + tail).joinToString(" · ")

internal val Title.isSeries: Boolean get() = kind == TitleKind.Series
