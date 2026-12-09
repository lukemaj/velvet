package com.velvet.feature.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.LogoStyle
import com.velvet.feature.api.Section
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRatings
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.notice
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.TABS_ZONE
import com.velvet.ui.Tab
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Where Home sends the viewer. */
interface HomeNavigator {
    fun openDetails(titleId: String)
    fun play(title: Title)
    fun openTab(tab: Tab)
    fun message(text: String)
}

internal const val HERO = "hero"
internal fun rowZone(rowId: String) = "row:$rowId"

/** Home as state: the hero's featured title, the rows, and where focus is. */
class HomeState(
    private val data: VelvetData,
    private val nav: HomeNavigator,
    private val scope: CoroutineScope,
    /** Home has the hero; the other sections are rows only. */
    val section: Section = Section.Home,
    /** Dwell delay before querying remote ratings for a focused hero slide, avoiding bursts when scrubbing. */
    private val heroRatingsDebounceMs: Long = HERO_RATINGS_DEBOUNCE_MS,
    /** How long a fetched hero rating stays fresh before revisiting the slide re-checks the repository. */
    private val heroRatingsTtlMs: Long = HERO_RATINGS_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : KeyTarget {
    val tab: Tab = when (section) {
        Section.Home -> Tab.Home
        Section.Movies -> Tab.Movies
        Section.Series -> Tab.Series
        Section.Library -> Tab.Library
    }
    val hasHero: Boolean get() = section == Section.Home

    /** False until the first rows arrive, so the screen can say it is loading. */
    var loaded by mutableStateOf(false)
        private set

    var featured by mutableStateOf<List<Title>>(emptyList())
        private set
    var featuredIndex by mutableIntStateOf(0)
        private set
    var rows by mutableStateOf<List<HomeRow>>(emptyList())
        private set

    val focus = ZoneFocus(zones(emptyList()), start = if (section == Section.Home) HERO else TABS_ZONE)
    private val rowStates = HashMap<String, LazyListState>()
    fun rowState(rowId: String): LazyListState = rowStates.getOrPut(rowId) { LazyListState() }

    val currentFeatured: Title? get() = featured.getOrNull(featuredIndex)

    // The saved watched flag of one title, as last read: the title's id and the flag.
    private var heroWatch by mutableStateOf<Pair<String, Boolean>?>(null)

    // Asynchronously enriched ratings per featured title id (never blocks Home hero load).
    private var heroRatings by mutableStateOf<Map<String, TitleRatings>>(emptyMap())
    private val requestedRatingsAtMs = HashMap<String, Long>()

    /** Ratings for [title], merging any asynchronously loaded Trakt/meta ratings over catalog values. */
    fun ratingsFor(title: Title): TitleRatings = title.ratings.mergeWith(heroRatings[title.id])

    // The flag of the title the hero shows now. Null while its lookup has not arrived: what
    // is held then is nothing, or an earlier title's flag.
    private val featuredWatched: Boolean? get() = heroWatch?.takeIf { it.first == currentFeatured?.id }?.second

    /**
     * Whether the account has the featured title marked watched: the saved flag,
     * also for a title that is not in the library, which most featured ones are not.
     * False until that title's own flag has been read.
     */
    val heroWatched: Boolean get() = featuredWatched == true

    // The title the hero shows now, for the lookup of its watched flag.
    private val featuredId = MutableStateFlow<String?>(null)

    /** Index of the focused row, or -1 while focus is on the hero or the tabs. */
    val focusedRow: Int
        get() {
            val zone = focus.zoneId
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
                    val loaded = try {
                        data.titles.ratings(id)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    requestedRatingsAtMs[id] = loaded?.fetchedAtMs ?: clockMs()
                    heroRatings = if (loaded != null) heroRatings + (id to loaded) else heroRatings - id
                }
            }
            scope.launch {
                data.home.featured.collect {
                    val hadHero = featured.isNotEmpty()
                    if (it.isEmpty()) {
                        heroRatings = emptyMap()
                        requestedRatingsAtMs.clear()
                    }
                    featured = it
                    featuredIndex = featuredIndex.coerceIn(0, maxOf(0, it.size - 1))
                    featuredId.value = currentFeatured?.id
                    // The hero arrives after the tabs took focus on an empty page.
                    if (!hadHero && it.isNotEmpty() && focus.zoneId == TABS_ZONE && !focus.hasVisited(HERO)) focus.focus(HERO)
                }
            }
        }
        scope.launch {
            data.home.rows(section).collect {
                val first = rows.isEmpty() && it.isNotEmpty()
                rows = it
                loaded = true
                focus.setZones(zones(it), fallback = top())
                if (first && !hasHero) focus.focus(rowZone(it.first().id))
            }
        }
    }

    /** Where focus rests when nothing else can take it. */
    private fun top(): String = if (hasHero && featured.isNotEmpty()) HERO else TABS_ZONE

    private fun zones(rows: List<HomeRow>): List<Zone> = buildList {
        add(
            Zone(
                TABS_ZONE, count = { Tab.entries.size }, fresh = true, enter = { tab.ordinal },
                neighbors = { key ->
                    if (key != RemoteKey.Down) emptyList()
                    else listOfNotNull(HERO.takeIf { hasHero }, rows.firstOrNull()?.let { rowZone(it.id) })
                },
                onAct = { if (Tab.entries[it] != tab) nav.openTab(Tab.entries[it]) },
            ),
        )
        add(
            Zone(
                // Play, Watchlist, Watched, Info.
                HERO, count = { if (featured.isEmpty()) 0 else 4 },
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
                        // The buttons show what the data layer holds, so a change that was not
                        // kept leaves them as they were; the viewer is told why.
                        1 -> scope.launch { data.watchState.setOnWatchlist(t.id, t.id !in data.watchState.watchlist.value).notice?.let(nav::message) }
                        // The same saved flag the button shows, so pressing it again takes the mark back.
                        // Until this title's flag has been read there is nothing to turn around: a
                        // press then could act on the flag of the title shown before.
                        2 -> featuredWatched?.let { watched -> scope.launch { data.watchState.setWatched(t.id, !watched).notice?.let(nav::message) } }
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
                            RemoteKey.Up -> if (i == 0) listOf(HERO, TABS_ZONE) else listOf(rowZone(rows[i - 1].id))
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
        featuredId.value = currentFeatured?.id
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            // Back climbs to the top of the page before it leaves it.
            if (focus.zoneId == top() || focus.zoneId == TABS_ZONE) return false
            focus.focus(top())
            return true
        }
        return focus.handle(key)
    }

    companion object {
        /** Short dwell on a hero slide before firing remote rating lookups. */
        const val HERO_RATINGS_DEBOUNCE_MS = 350L

        /** Matches the 24 h ratings cache TTL so revisiting a slide re-checks freshness. */
        const val HERO_RATINGS_TTL_MS = 24L * 60L * 60L * 1000L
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
internal fun rowTops(rows: List<HomeRow>, firstTop: Int): IntArray {
    val tops = IntArray(rows.size)
    var y = firstTop
    rows.forEachIndexed { i, row ->
        tops[i] = y
        y += if (row is HomeRow.ContinueWatching) 302 else 372
    }
    return tops
}

/**
 * The hero wordmark's size by name length, so even a long name fits the hero's
 * width in two left-aligned lines.
 */
internal fun logoSize(title: Title): Float {
    val base = when {
        title.name.length <= 12 -> 128f
        title.name.length <= 18 -> 74f
        title.name.length <= 30 -> 70f
        title.name.length <= 44 -> 64f
        else -> 56f
    }
    // Condensed scales optically by 1.2x, so cap 2-line Condensed titles so they stay below TopBar.
    return if (title.name.length > 12 && title.logoStyle == LogoStyle.Condensed) {
        minOf(base, 60f)
    } else {
        base
    }
}

internal val Title.isSeries: Boolean get() = kind == TitleKind.Series
