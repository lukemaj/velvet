package com.velvet.feature.home

import androidx.compose.runtime.*
import com.velvet.feature.api.*
import com.velvet.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

interface HomeNavigator {
    fun openDetails(titleId: String)
    fun play(title: Title)
    fun openTab(tab: Tab)
    fun message(text: String)
}

internal const val HERO = "hero"
internal fun rowZone(rowId: String) = "row:$rowId"

class HomeState(
    private val data: VelvetData,
    private val nav: HomeNavigator,
    private val scope: CoroutineScope,
    val section: Section = Section.Home,
    private val heroRatingsDebounceMs: Long = HERO_RATINGS_DEBOUNCE_MS,
    private val heroRatingsTtlMs: Long = HERO_RATINGS_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : KeyTarget {
    val tab: Tab = when (section) {
        Section.Home -> Tab.Home
        Section.Movies -> Tab.Movies
        Section.Series -> Tab.Series
        Section.Library -> Tab.Library
        Section.Lists -> Tab.Lists
    }
    val hasHero: Boolean get() = section == Section.Home

    var loaded by mutableStateOf(false)
        private set
    var featured by mutableStateOf<List<Title>>(emptyList())
        private set
    var featuredIndex by mutableIntStateOf(0)
        private set
    /** The rows on screen, top to bottom; a grid is here as its lines (see [layoutRows]). */
    var rows by mutableStateOf<List<HomeRow>>(emptyList())
        private set
    private var gridLines: Set<String> = emptySet()

    val focus = ZoneFocus(zones(emptyList()), start = if (section == Section.Home) HERO else TABS_ZONE)
    private val rowStates = HashMap<String, CardRowState>()
    fun rowState(rowId: String): CardRowState = rowStates.getOrPut(rowId) { CardRowState() }

    val currentFeatured: Title? get() = featured.getOrNull(featuredIndex)
    private var heroWatch by mutableStateOf<Pair<String, Boolean>?>(null)
    private var heroRatings by mutableStateOf<Map<String, TitleRatings>>(emptyMap())
    private val requestedRatingsAtMs = HashMap<String, Long>()

    fun ratingsFor(title: Title): TitleRatings = title.ratings.mergeWith(heroRatings[title.id])
    private val featuredWatched: Boolean? get() = heroWatch?.takeIf { it.first == currentFeatured?.id }?.second
    val heroWatched: Boolean get() = featuredWatched == true
    private val featuredId = MutableStateFlow<String?>(null)

    val focusedRow: Int
        get() {
            val zone = focus.contentZone
            return if (zone.startsWith("row:")) rows.indexOfFirst { rowZone(it.id) == zone } else -1
        }

    init {
        if (hasHero) {
            scope.launch {
                @OptIn(ExperimentalCoroutinesApi::class)
                featuredId.flatMapLatest { id -> if (id == null) flowOf(null) else data.titles.watch(id).map { id to it.watched } }.collect { heroWatch = it }
            }
            scope.launch {
                featuredId.collectLatest { id ->
                    if (id == null) return@collectLatest
                    val fetchedAt = requestedRatingsAtMs[id]
                    if (fetchedAt != null && (clockMs() - fetchedAt) < heroRatingsTtlMs) return@collectLatest
                    if (heroRatingsDebounceMs > 0L) delay(heroRatingsDebounceMs)
                    val loaded = try { data.titles.ratings(id) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                    requestedRatingsAtMs[id] = loaded?.fetchedAtMs ?: clockMs()
                    heroRatings = if (loaded != null) heroRatings + (id to loaded) else heroRatings - id
                }
            }
            scope.launch {
                data.home.featured.collect {
                    val hadHero = featured.isNotEmpty()
                    if (it.isEmpty()) { heroRatings = emptyMap(); requestedRatingsAtMs.clear() }
                    featured = it
                    featuredIndex = featuredIndex.coerceIn(0, maxOf(0, it.size - 1))
                    featuredId.value = currentFeatured?.id
                    if (!hadHero && it.isNotEmpty() && focus.zoneId == TABS_ZONE && !focus.hasVisited(HERO)) focus.focus(HERO)
                }
            }
        }
        scope.launch {
            data.home.rows(section).collect { loadedRows ->
                val shown = layoutRows(loadedRows)
                val first = rows.isEmpty() && shown.isNotEmpty()
                gridLines = gridLineIds(loadedRows)
                rows = shown
                loaded = true
                focus.setZones(zones(shown), fallback = top())
                if (first && !hasHero) focus.focus(rowZone(shown.first().id))
            }
        }
    }

    private fun top(): String = if (hasHero && featured.isNotEmpty()) HERO else TABS_ZONE
    private fun firstContent(): String? = if (hasHero && featured.isNotEmpty()) HERO else rows.firstOrNull()?.let { rowZone(it.id) }

    private fun zones(rows: List<HomeRow>): List<Zone> = buildList {
        add(railZone(tab, { focus }, ::firstContent) { nav.openTab(it) })
        add(
            Zone(
                HERO, count = { if (featured.isEmpty()) 0 else 4 },
                neighbors = {
                    when (it) {
                        RemoteKey.Left -> listOf(TABS_ZONE)
                        RemoteKey.Down -> rows.firstOrNull()?.let { r -> listOf(rowZone(r.id)) }.orEmpty()
                        else -> emptyList()
                    }
                },
                onAct = { i ->
                    val t = currentFeatured ?: return@Zone
                    when (i) {
                        0 -> nav.play(t)
                        1 -> scope.launch { data.watchState.setOnWatchlist(t.id, t.id !in data.watchState.watchlist.value).notice?.let(nav::message) }
                        2 -> featuredWatched?.let { w -> scope.launch { data.watchState.setWatched(t.id, !w).notice?.let(nav::message) } }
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
                            RemoteKey.Up -> if (i == 0) listOfNotNull(HERO.takeIf { hasHero }) else listOf(rowZone(rows[i - 1].id))
                            RemoteKey.Down -> rows.getOrNull(i + 1)?.let { r -> listOf(rowZone(r.id)) }.orEmpty()
                            RemoteKey.Left -> listOf(TABS_ZONE)
                            else -> emptyList()
                        }
                    },
                    onEdge = { key ->
                        // Between lines of a grid, Up and Down keep the column.
                        val next = when (key) { RemoteKey.Up -> rows.getOrNull(i - 1); RemoteKey.Down -> rows.getOrNull(i + 1); else -> null }
                        next != null && row.id in gridLines && next.id in gridLines && focus.focus(rowZone(next.id), focus.index.coerceAtMost(next.size - 1))
                    },
                    onAct = { n -> row.titleAt(n)?.let { nav.openDetails(it.id) } },
                ),
            )
        }
    }

    internal suspend fun rotateFeatured() {
        // Only hero button changes restart the interval while browsing content.
        snapshotFlow {
            when {
                featured.size < 2 || focus.zoneId == TABS_ZONE -> null
                focus.zoneId == HERO -> focus.index
                else -> -1
            }
        }.collectLatest { button ->
            if (button == null) return@collectLatest
            while (true) {
                delay(8_000L)
                advanceFeatured()
            }
        }
    }

    internal fun advanceFeatured() {
        if (featured.size < 2 || focus.zoneId == TABS_ZONE) return
        featuredIndex = (featuredIndex + 1) % featured.size
        featuredId.value = currentFeatured?.id
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) return focus.backTowardsRail { it.startsWith("row:") }
        return focus.handle(key)
    }

    companion object {
        const val HERO_RATINGS_DEBOUNCE_MS = 350L
        const val HERO_RATINGS_TTL_MS = 24L * 60L * 60L * 1000L
    }
}

internal val HomeRow.size: Int get() = when (this) {
    is HomeRow.ContinueWatching -> items.size; is HomeRow.Posters -> items.size; is HomeRow.Grid -> items.size
}
internal fun HomeRow.titleAt(i: Int): Title? = when (this) {
    is HomeRow.ContinueWatching -> items.getOrNull(i)?.title; is HomeRow.Posters -> items.getOrNull(i); is HomeRow.Grid -> items.getOrNull(i)
}

/** Posters that fit across the screen: content from the rail's clearance, 190 px posters, 28 px gaps, an 80 px end margin. */
internal const val GRID_COLUMNS = 7

/** Splits each grid into lines of [columns] posters. The first line keeps the grid's id and heading; the rest have none. */
internal fun layoutRows(rows: List<HomeRow>, columns: Int = GRID_COLUMNS): List<HomeRow> = rows.flatMap { row ->
    if (row !is HomeRow.Grid) listOf(row)
    else row.items.chunked(columns).mapIndexed { k, line -> HomeRow.Posters(if (k == 0) row.id else "${row.id}#$k", if (k == 0) row.heading else "", line) }
}

internal fun gridLineIds(rows: List<HomeRow>, columns: Int = GRID_COLUMNS): Set<String> = buildSet {
    rows.filterIsInstance<HomeRow.Grid>().forEach { g -> for (k in 0 until (g.items.size + columns - 1) / columns) add(if (k == 0) g.id else "${g.id}#$k") }
}

internal fun rowTops(rows: List<HomeRow>, firstTop: Int): IntArray {
    var y = firstTop
    return IntArray(rows.size) { i ->
        y.also { y += when { rows[i] is HomeRow.ContinueWatching -> 302; rows[i].heading.isEmpty() -> GRID_LINE_PITCH; else -> 372 } }
    }
}

/** A grid line without a heading: the poster and the gap under it. */
internal const val GRID_LINE_PITCH = 314

internal fun logoSize(title: Title): Float {
    val base = when {
        title.name.length <= 12 -> 128f
        title.name.length <= 18 -> 74f
        title.name.length <= 30 -> 70f
        title.name.length <= 44 -> 64f
        else -> 56f
    }
    return if (title.name.length > 12 && title.logoStyle == LogoStyle.Condensed) minOf(base, 60f) else base
}

internal val Title.isSeries: Boolean get() = kind == TitleKind.Series
