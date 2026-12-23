package com.velvet.feature.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.Section
import com.velvet.feature.api.Title
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.formatRuntime
import com.velvet.ui.ActionButton
import com.velvet.ui.Art
import com.velvet.ui.ArtScrim
import com.velvet.ui.CardRow
import com.velvet.ui.Chip
import com.velvet.ui.CircleButton
import com.velvet.ui.ContinueCard
import com.velvet.ui.Motion
import com.velvet.ui.PosterCard
import com.velvet.ui.RatingChip
import com.velvet.ui.TitleAction
import com.velvet.ui.TitleLogo
import com.velvet.ui.RAIL_CLEAR
import com.velvet.ui.SideRail
import com.velvet.ui.VIcon
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.WhitePill
import com.velvet.ui.a11yHidden
import com.velvet.ui.continueStateDescription
import com.velvet.ui.focusedState
import com.velvet.ui.px
import com.velvet.ui.zoneItem

internal const val HOME_RAIL_TEST_TAG = "home_rail"
internal const val HOME_HERO_LOGO_TEST_TAG = "home_hero_logo"
internal const val HOME_HERO_RATINGS_TEST_TAG = "home_hero_ratings"
internal const val HOME_HERO_BUTTONS_TEST_TAG = "home_hero_buttons"
internal const val HOME_FIRST_ROW_TEST_TAG = "home_first_row"

@Composable
fun HomeScreen(state: HomeState, watchState: WatchStateRepository, modifier: Modifier = Modifier) {
    val rows = state.rows
    val tops = remember(rows, state.hasHero) { rowTops(rows, if (state.hasHero) 576 else 210) }
    val pinned = if (state.hasHero) 0 else -1
    val focusedRow by remember(state) { derivedStateOf { state.focusedRow } }
    val targetPageY = if (focusedRow > pinned && focusedRow >= 0) tops[focusedRow] - 210f else 0f
    val pageY = remember { Animatable(targetPageY) }
    var slideStartPageY by remember { mutableFloatStateOf(targetPageY) }
    var settledRow by remember { mutableIntStateOf(focusedRow) }
    var mountedStart by remember { mutableIntStateOf(0) }
    var mountedEnd by remember { mutableIntStateOf(5) }

    LaunchedEffect(targetPageY, focusedRow, rows.size) {
        val lastIdx = (rows.size - 1).coerceAtLeast(0)
        val anchor = focusedRow.coerceAtLeast(0)
        if (rows.isNotEmpty()) {
            // Keep the vertical window covering the current slide path plus bounded margins so
            // sustained Up/Down repeat slides the window instead of mounting every row.
            val minY = minOf(pageY.value, targetPageY)
            val maxY = maxOf(pageY.value, targetPageY)
            var visStart = anchor.coerceAtMost(lastIdx)
            var visEnd = (anchor + 2).coerceAtMost(lastIdx)
            for (idx in rows.indices) {
                val top = tops[idx]
                if (top + 440f > minY && top < maxY + 1080f) {
                    if (idx < visStart) visStart = idx
                    if (idx > visEnd) visEnd = idx
                }
            }
            val minStart = (visStart - 4).coerceAtLeast(0)
            val maxEnd = maxOf((visEnd + 3).coerceAtMost(lastIdx), minOf(5, lastIdx))
            mountedStart = minOf(mountedStart, visStart).coerceAtLeast(minStart)
            mountedEnd = maxOf(mountedEnd, visEnd).coerceAtMost(maxEnd)
        }
        slideStartPageY = pageY.value
        if (pageY.value != targetPageY) pageY.animateTo(targetPageY, Motion.page())
        slideStartPageY = targetPageY
        settledRow = focusedRow
        if (rows.isEmpty()) return@LaunchedEffect
        val wantStart = (anchor - 4).coerceAtLeast(0)
        val wantEnd = (anchor + 2).coerceAtMost(lastIdx)
        val finalStart = if (mountedStart > (anchor - 1).coerceAtLeast(0) || mountedStart < (wantStart - 2).coerceAtLeast(0)) wantStart else mountedStart
        val finalEnd = if (mountedEnd < (anchor + 2).coerceAtMost(lastIdx) || mountedEnd > (wantEnd + 3).coerceAtMost(lastIdx)) {
            maxOf(wantEnd, minOf(5, lastIdx))
        } else {
            mountedEnd.coerceAtMost(lastIdx)
        }
        // Step off-screen disposes and mounts one row per idle frame so no single frame stalls.
        while (mountedStart != finalStart || mountedEnd != finalEnd) {
            withFrameNanos { }
            when {
                mountedStart < finalStart -> mountedStart++
                mountedEnd > finalEnd -> mountedEnd--
                mountedStart > finalStart -> mountedStart--
                mountedEnd < finalEnd -> mountedEnd++
            }
        }
    }
    val activeStart = if (rows.isEmpty()) 0 else mountedStart.coerceIn(0, rows.lastIndex)
    val activeEnd = if (rows.isEmpty()) -1 else mountedEnd.coerceIn(activeStart, rows.lastIndex)
    val settledPageY = if (settledRow > pinned && settledRow >= 0 && settledRow < tops.size) tops[settledRow] - 210f else 0f
    val minPageY = minOf(targetPageY, slideStartPageY)
    val maxPageY = maxOf(targetPageY, slideStartPageY)

    Box(modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = -pageY.value.px.toPx() }) {
            if (state.hasHero) {
                val heroA11yHidden = remember(state) {
                    { state.focus.zoneId != HERO && settledRow > 0 }
                }
                HeroLayer(
                    state, watchState,
                    scrolled = focusedRow > 0,
                    backdropOffscreen = minPageY >= 760f,
                    a11yHidden = heroA11yHidden,
                )
            }
            if (rows.isEmpty() && state.featured.isEmpty()) {
                VText(
                    when {
                        !state.loaded -> "Loading…"
                        state.section == Section.Lists -> "No Trakt lists to show"
                        else -> "Nothing here yet"
                    }, 30,
                    Modifier.padding(start = RAIL_CLEAR.px, top = 210.px), weight = 700, color = VelvetColors.Dim,
                )
            }
            for (i in activeStart..activeEnd) {
                val row = rows[i]
                val rowTop = tops[i]
                val drawHidden = (rowTop - maxPageY >= 1080f) || (rowTop + 440f - minPageY <= 0f)
                key(row.id) {
                    val offscreenInitially = remember(row.id) {
                        rowTop - settledPageY >= 1080f
                    }
                    val zoneId = rowZone(row.id)
                    val rowA11yHidden = remember(state, zoneId, i, rowTop, tops, pinned) {
                        {
                            if (state.focus.zoneId == zoneId) {
                                false
                            } else {
                                val sr = settledRow
                                val sp = if (sr > pinned && sr >= 0 && sr < tops.size) tops[sr] - 210f else 0f
                                i < sr || (rowTop - sp >= 1080f)
                            }
                        }
                    }
                    RowSection(
                        state, row, top = rowTop, above = i < focusedRow, first = i == 0,
                        prewarmAhead = when {
                            i == 0 -> 12
                            i <= 3 -> 7
                            else -> 0
                        },
                        drawHidden = drawHidden,
                        a11yHidden = rowA11yHidden,
                        initiallyOffscreen = offscreenInitially,
                    )
                }
            }
        }
        if (!state.hasHero) {
            VText(state.tab.label, 48, Modifier.padding(start = RAIL_CLEAR.px, top = 96.px), weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
        }
        SideRail(state.tab, state.focus, Modifier.testTag(HOME_RAIL_TEST_TAG))
    }
}

@Composable
private fun HeroLayer(
    state: HomeState,
    watchState: WatchStateRepository,
    scrolled: Boolean,
    backdropOffscreen: Boolean,
    a11yHidden: () -> Boolean,
) {
    if (!scrolled) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(state, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { state.rotateFeatured() }
        }
    }
    val heroAlpha = animateFloatAsState(if (scrolled) 0f else 1f, Motion.fade(), label = "hero")
    Box(Modifier.a11yHidden(a11yHidden)) {
        // Keep Backdrop opaque (BlendMode.Src) while on-screen; skip drawing once settled above y=0.
        Box(Modifier.drawWithContent { if (!backdropOffscreen) drawContent() }) {
            Backdrop(state)
        }
        Box(
            Modifier
                .graphicsLayer {
                    this.alpha = heroAlpha.value
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
                .drawWithContent { if (heroAlpha.value > 0.01f) drawContent() },
        ) {
            Hero(state, watchState)
        }
    }
}

@Composable
private fun Backdrop(state: HomeState) {
    val current = state.currentFeatured
    var shown by remember { mutableStateOf(current) }
    var previous by remember { mutableStateOf<Title?>(null) }
    val transition = remember { Animatable(1f) }
    LaunchedEffect(current?.id, current?.backdrop) {
        if (shown?.id != current?.id || shown?.backdrop != current?.backdrop) {
            previous = shown
            shown = current
            transition.snapTo(0f)
            transition.animateTo(1f, tween(Motion.BACKDROP_MS))
            previous = null
        }
    }
    Box(Modifier.fillMaxWidth().height(760.px)) {
        val prev = previous
        if (prev != null && transition.value < 1f) {
            Art(prev.backdrop, 960, 380, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, scrim = ArtScrim.Hero)
            if (shown != null) {
                Box(
                    Modifier.fillMaxSize().graphicsLayer {
                        alpha = transition.value
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    },
                ) {
                    Art(shown!!.backdrop, 960, 380, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, scrim = ArtScrim.Hero)
                }
            }
        } else if (shown != null) {
            // Settled: draw directly with BlendMode.Src and zero intermediate graphicsLayer.
            Art(shown!!.backdrop, 960, 380, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, scrim = ArtScrim.Hero)
        }
    }
}

@Composable
private fun Hero(state: HomeState, watchState: WatchStateRepository) {
    val target = state.featuredIndex
    var shown by remember { mutableIntStateOf(target) }
    val textAlpha = remember { Animatable(1f) }
    LaunchedEffect(target) {
        if (shown != target) {
            textAlpha.animateTo(0f, tween(140))
            shown = target
        }
        textAlpha.animateTo(1f, tween(140))
    }
    val title = state.featured.getOrNull(shown) ?: return
    val focus = state.focus
    val ratingChips = state.ratingsFor(title).chips()
    val hasRatings = ratingChips.isNotEmpty()
    Box(Modifier.padding(start = RAIL_CLEAR.px).width(900.px).height(535.px), contentAlignment = Alignment.BottomStart) {
        Column {
            Column(Modifier.graphicsLayer { alpha = textAlpha.value; compositingStrategy = CompositingStrategy.Offscreen }) {
                TitleLogo(title, logoSize(title), Modifier.testTag(HOME_HERO_LOGO_TEST_TAG), maxLines = if (title.name.length <= 12) 1 else 2)
                MetaLine(title.metaLine(title.runtimeMinutes?.let(::formatRuntime) ?: title.year), title, Modifier.padding(top = (if (hasRatings) 18 else 26).px))
                if (hasRatings) {
                    Row(
                        Modifier.padding(top = 10.px).wrapContentWidth(Alignment.Start, unbounded = true).semantics(mergeDescendants = true) {}.testTag(HOME_HERO_RATINGS_TEST_TAG),
                        horizontalArrangement = Arrangement.spacedBy(10.px), verticalAlignment = Alignment.CenterVertically,
                    ) { ratingChips.forEach { RatingChip(it) } }
                }
                VText(
                    title.synopsis, 28,
                    Modifier.padding(top = (if (hasRatings) 12 else 16).px).widthIn(max = 760.px),
                    color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = if (hasRatings) 1 else 2,
                )
            }
            Row(
                Modifier.padding(top = (if (hasRatings) 24 else 28).px).wrapContentWidth(Alignment.Start, unbounded = true).testTag(HOME_HERO_BUTTONS_TEST_TAG),
                horizontalArrangement = Arrangement.spacedBy(16.px), verticalAlignment = Alignment.CenterVertically,
            ) {
                val onList by watchState.watchlist.collectAsState()
                val live = state.currentFeatured ?: title
                val play by focus.focusedState(HERO, 0)
                val list by focus.focusedState(HERO, 1)
                val seen by focus.focusedState(HERO, 2)
                val info by focus.focusedState(HERO, 3)
                val listed = live.id in onList
                val isWatched = state.heroWatched
                WhitePill("Play", VIcon.Play, play, Modifier.zoneItem(focus, HERO, 0, "Play ${live.name}"))
                ActionButton(TitleAction.Watchlist, on = listed, focused = list, modifier = Modifier.zoneItem(focus, HERO, 1, TitleAction.Watchlist.label(listed)))
                ActionButton(TitleAction.Watched, on = isWatched, focused = seen, modifier = Modifier.zoneItem(focus, HERO, 2, TitleAction.Watched.label(isWatched)))
                CircleButton(VIcon.Info, info, Modifier.zoneItem(focus, HERO, 3, "Details"))
            }
        }
    }
    Dots(state)
}

@Composable
internal fun MetaLine(text: String, title: Title, modifier: Modifier = Modifier) {
    Row(
        modifier.wrapContentWidth(Alignment.Start, unbounded = true).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.px), verticalAlignment = Alignment.CenterVertically,
    ) {
        VText(text, 26, Modifier.padding(end = 8.px), weight = 600, color = VelvetColors.white(0.86f), maxLines = 1)
        title.badges.forEach { Chip(it) }
        title.ageRating?.let { Chip(it) }
    }
}

@Composable
private fun Dots(state: HomeState) {
    val count = state.featured.size
    if (count == 0) return
    val progresses = List(count) { i -> animateFloatAsState(if (i == state.featuredIndex) 1f else 0f, tween(200), label = "dot") }
    Spacer(
        Modifier.fillMaxWidth().offset(y = 548.px).height(10.px).drawBehind {
            val h = size.height
            val gap = 12.px.toPx()
            val extra = 20.px.toPx()
            var totalW = (count - 1) * gap
            for (i in 0 until count) totalW += h + extra * progresses[i].value
            var x = (size.width - totalW) / 2f
            val r = CornerRadius(h / 2f)
            for (i in 0 until count) {
                val p = progresses[i].value
                val w = h + extra * p
                drawRoundRect(Color.White.copy(alpha = 0.35f + 0.65f * p), Offset(x, 0f), Size(w, h), r)
                x += w + gap
            }
        },
    )
}

@Composable
private fun RowSection(
    state: HomeState,
    row: HomeRow,
    top: Int,
    above: Boolean,
    first: Boolean = false,
    prewarmAhead: Int = 7,
    drawHidden: Boolean = false,
    a11yHidden: () -> Boolean = { false },
    initiallyOffscreen: Boolean = false,
) {
    val alpha = animateFloatAsState(if (above) 0f else 1f, Motion.fade(), label = "row")
    Column(
        Modifier
            .offset(y = top.px)
            .graphicsLayer {
                this.alpha = alpha.value
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .drawWithContent { if (!drawHidden && alpha.value > 0.01f) drawContent() }
            .a11yHidden(a11yHidden)
            .let { if (first) it.testTag(HOME_FIRST_ROW_TEST_TAG) else it },
    ) {
        val headed = row.heading.isNotEmpty()
        if (headed) VText(row.heading, 30, Modifier.padding(start = RAIL_CLEAR.px).height(36.px).zIndex(1f), weight = 700, letterSpacingEm = -0.01f, maxLines = 1)
        val zone = rowZone(row.id)
        when (row) {
            is HomeRow.ContinueWatching -> CardRow(
                row.items, state.focus, zone, state.rowState(row.id), itemWidth = 400, key = { it.title.id }, label = { it.title.name },
                modifier = Modifier.padding(top = 22.px),
                stateDescription = { continueStateDescription(it.progress) },
                afterShift = 32,
                initiallyOffscreen = initiallyOffscreen,
                prewarmAhead = prewarmAhead,
                start = RAIL_CLEAR,
            ) { item, _, focused, after -> ContinueCard(item, focused, after) }

            is HomeRow.Posters -> CardRow(
                row.items, state.focus, zone, state.rowState(row.id), itemWidth = 190, key = { it.id }, label = { it.name },
                modifier = Modifier.padding(top = if (headed) 22.px else 0.px),
                afterShift = 16,
                initiallyOffscreen = initiallyOffscreen,
                prewarmAhead = prewarmAhead,
                start = RAIL_CLEAR,
            ) { item, _, focused, after -> PosterCard(item, focused, after) }

            is HomeRow.Grid -> error("HomeState lays a grid out as lines")
        }
    }
}
