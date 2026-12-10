package com.velvet.feature.home

import androidx.compose.foundation.lazy.LazyListState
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
    }
    val hasHero: Boolean get() = section == Section.Home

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
    private var heroWatch by mutableStateOf<Pair<String, Boolean>?>(null)
    private var heroRatings by mutableStateOf<Map<String, TitleRatings>>(emptyMap())
    private val requestedRatingsAtMs = HashMap<String, Long>()

    fun ratingsFor(title: Title): TitleRatings = title.ratings.mergeWith(heroRatings[title.id])
    private val featuredWatched: Boolean? get() = heroWatch?.takeIf { it.first == currentFeatured?.id }?.second
    val heroWatched: Boolean get() = featuredWatched == true
    private val featuredId = MutableStateFlow<String?>(null)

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
            data.home.rows(section).collect {
                val first = rows.isEmpty() && it.isNotEmpty()
                rows = it
                loaded = true
                focus.setZones(zones(it), fallback = top())
                if (first && !hasHero) focus.focus(rowZone(it.first().id))
            }
        }
    }

    private fun top(): String = if (hasHero && featured.isNotEmpty()) HERO else TABS_ZONE

    private fun zones(rows: List<HomeRow>): List<Zone> = buildList {
        add(
            Zone(
                TABS_ZONE, count = { Tab.entries.size }, fresh = true, enter = { tab.ordinal },
                neighbors = { if (it == RemoteKey.Down) listOfNotNull(HERO.takeIf { hasHero }, rows.firstOrNull()?.let { r -> rowZone(r.id) }) else emptyList() },
                onAct = { if (Tab.entries[it] != tab) nav.openTab(Tab.entries[it]) },
            ),
        )
        add(
            Zone(
                HERO, count = { if (featured.isEmpty()) 0 else 4 },
                neighbors = {
                    when (it) {
                        RemoteKey.Up -> listOf(TABS_ZONE)
                        RemoteKey.Down -> rows.firstOrNull()?.let { r -> listOf(rowZone(r.id)) }.orEmpty()
                        else -> emptyList()
                    }
                },
                onEdge = { when (it) { RemoteKey.Left -> { feature(-1); true }; RemoteKey.Right -> { feature(1); true }; else -> false } },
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
            if (focus.zoneId == top() || focus.zoneId == TABS_ZONE) return false
            focus.focus(top())
            return true
        }
        return focus.handle(key)
    }

    companion object {
        const val HERO_RATINGS_DEBOUNCE_MS = 350L
        const val HERO_RATINGS_TTL_MS = 24L * 60L * 60L * 1000L
    }
}

internal val HomeRow.size: Int get() = when (this) { is HomeRow.ContinueWatching -> items.size; is HomeRow.Posters -> items.size }
internal fun HomeRow.titleAt(i: Int): Title? = when (this) { is HomeRow.ContinueWatching -> items.getOrNull(i)?.title; is HomeRow.Posters -> items.getOrNull(i) }

internal fun rowTops(rows: List<HomeRow>, firstTop: Int): IntArray {
    var y = firstTop
    return IntArray(rows.size) { i -> y.also { y += if (rows[i] is HomeRow.ContinueWatching) 302 else 372 } }
}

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
