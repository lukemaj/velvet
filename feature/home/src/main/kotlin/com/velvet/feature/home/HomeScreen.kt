package com.velvet.feature.home

import androidx.compose.animation.Crossfade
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.zIndex
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.Title
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.formatRuntime
import com.velvet.ui.ActionButton
import com.velvet.ui.Art
import com.velvet.ui.CardRow
import com.velvet.ui.Chip
import com.velvet.ui.CircleButton
import com.velvet.ui.ContinueCard
import com.velvet.ui.Motion
import com.velvet.ui.PosterCard
import com.velvet.ui.RatingChip
import com.velvet.ui.TitleAction
import com.velvet.ui.TitleLogo
import com.velvet.ui.TopBar
import com.velvet.ui.VIcon
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.WhitePill
import com.velvet.ui.continueStateDescription
import com.velvet.ui.focusedState
import com.velvet.ui.px
import com.velvet.ui.zoneItem

internal const val HOME_TOP_BAR_TEST_TAG = "home_top_bar"
internal const val HOME_HERO_LOGO_TEST_TAG = "home_hero_logo"
internal const val HOME_HERO_RATINGS_TEST_TAG = "home_hero_ratings"
internal const val HOME_HERO_BUTTONS_TEST_TAG = "home_hero_buttons"
internal const val HOME_FIRST_ROW_TEST_TAG = "home_first_row"

internal fun Modifier.heroScrim(): Modifier = drawWithCache {
    val left = Brush.horizontalGradient(0f to Color.Black.copy(alpha = 0.82f), 0.3f to Color.Black.copy(alpha = 0.5f), 0.62f to Color.Transparent)
    val bottom = Brush.verticalGradient(0.44f to Color.Transparent, 0.78f to Color.Black.copy(alpha = 0.72f), 1f to Color.Black)
    val top = Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.55f), 0.22f to Color.Transparent)
    onDrawWithContent {
        drawContent()
        drawRect(left)
        drawRect(bottom)
        drawRect(top)
    }
}

@Composable
fun HomeScreen(state: HomeState, watchState: WatchStateRepository, modifier: Modifier = Modifier) {
    val rows = state.rows
    val tops = remember(rows, state.hasHero) { rowTops(rows, if (state.hasHero) 576 else 210) }
    val pinned = if (state.hasHero) 0 else -1
    val focusedRow by remember(state) { derivedStateOf { state.focusedRow } }
    val pageY by animateFloatAsState(if (focusedRow > pinned && focusedRow >= 0) tops[focusedRow] - 210f else 0f, Motion.page(), label = "page")

    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = -pageY.px.toPx() }) {
            if (state.hasHero) HeroLayer(state, watchState, scrolled = focusedRow > 0)
            if (rows.isEmpty() && state.featured.isEmpty()) {
                VText(
                    if (state.loaded) "Nothing here yet" else "Loading…", 30,
                    Modifier.padding(start = 80.px, top = 210.px), weight = 700, color = VelvetColors.Dim,
                )
            }
            rows.forEachIndexed { i, row ->
                if (i in (focusedRow - 1)..(focusedRow + 3)) {
                    key(row.id) { RowSection(state, row, top = tops[i], above = i < focusedRow, first = i == 0) }
                }
            }
        }
        TopBar(state.tab, state.focus, Modifier.testTag(HOME_TOP_BAR_TEST_TAG))
    }
}

@Composable
private fun HeroLayer(state: HomeState, watchState: WatchStateRepository, scrolled: Boolean) {
    val alpha = animateFloatAsState(if (scrolled) 0f else 1f, Motion.fade(), label = "hero")
    val present by remember { derivedStateOf { alpha.value > 0f } }
    if (!present && scrolled) return
    Box(Modifier.graphicsLayer { this.alpha = alpha.value }) {
        Backdrop(state)
        Hero(state, watchState)
    }
}

@Composable
private fun Backdrop(state: HomeState) {
    Box(Modifier.fillMaxWidth().height(760.px)) {
        Crossfade(state.currentFeatured, Modifier.fillMaxSize(), animationSpec = tween(Motion.BACKDROP_MS), label = "backdrop") { title ->
            if (title != null) Art(title.backdrop, 1280, 720, Modifier.fillMaxSize())
        }
        Box(Modifier.fillMaxSize().heroScrim())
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
    Box(Modifier.padding(start = 80.px).width(900.px).height(535.px), contentAlignment = Alignment.BottomStart) {
        Column {
            Column(Modifier.graphicsLayer { alpha = textAlpha.value }) {
                TitleLogo(title, logoSize(title), Modifier.testTag(HOME_HERO_LOGO_TEST_TAG), maxLines = if (title.name.length <= 12) 1 else 2)
                MetaLine(title.metaLine(title.runtimeMinutes?.let(::formatRuntime) ?: title.year), title, Modifier.padding(top = (if (hasRatings) 18 else 26).px))
                if (hasRatings) {
                    Row(
                        Modifier.padding(top = 10.px).wrapContentWidth(Alignment.Start, unbounded = true).testTag(HOME_HERO_RATINGS_TEST_TAG),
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
        modifier.wrapContentWidth(Alignment.Start, unbounded = true),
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
private fun RowSection(state: HomeState, row: HomeRow, top: Int, above: Boolean, first: Boolean = false) {
    val alpha by animateFloatAsState(if (above) 0f else 1f, Motion.fade(), label = "row")
    Column(
        Modifier
            .offset(y = top.px)
            .graphicsLayer { this.alpha = alpha }
            .let { if (first) it.testTag(HOME_FIRST_ROW_TEST_TAG) else it },
    ) {
        VText(row.heading, 30, Modifier.padding(start = 80.px).height(36.px).zIndex(1f), weight = 700, letterSpacingEm = -0.01f, maxLines = 1)
        val zone = rowZone(row.id)
        when (row) {
            is HomeRow.ContinueWatching -> CardRow(
                row.items, state.focus, zone, state.rowState(row.id), itemWidth = 400, key = { it.title.id }, label = { it.title.name },
                modifier = Modifier.padding(top = 22.px),
                stateDescription = { continueStateDescription(it.progress) },
                afterShift = 32,
            ) { item, _, focused, after -> ContinueCard(item, focused, after) }

            is HomeRow.Posters -> CardRow(
                row.items, state.focus, zone, state.rowState(row.id), itemWidth = 190, key = { it.id }, label = { it.name },
                modifier = Modifier.padding(top = 22.px),
                afterShift = 16,
            ) { item, _, focused, after -> PosterCard(item, focused, after) }
        }
    }
}
