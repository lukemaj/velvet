package com.velvet.feature.details

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.zIndex
import com.velvet.feature.api.LogoStyle
import com.velvet.feature.api.Title
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.formatRuntime
import com.velvet.ui.ActionButton
import com.velvet.ui.AmberTag
import com.velvet.ui.Art
import com.velvet.ui.CardRow
import com.velvet.ui.ColumnScroll
import com.velvet.ui.Chip
import com.velvet.ui.GlassButton
import com.velvet.ui.ListRow
import com.velvet.ui.Motion
import com.velvet.ui.PopupMenu
import com.velvet.ui.ProgressBar
import com.velvet.ui.RatingChip
import com.velvet.ui.TitleAction
import com.velvet.ui.TitleLogo
import com.velvet.ui.VIcon
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.VelvetIcon
import com.velvet.ui.WhitePill
import com.velvet.ui.WideCard
import com.velvet.ui.focusedState
import com.velvet.ui.insetLine
import com.velvet.ui.px
import com.velvet.ui.zoneItem

private const val SHEET_VISIBLE = 7
internal const val DETAILS_HERO_TEST_TAG = "details_hero"
internal const val DETAILS_RATINGS_TEST_TAG = "details_ratings"
internal const val DETAILS_BUTTONS_TEST_TAG = "details_buttons"
internal const val DETAILS_BOTTOM_ROW_TEST_TAG = "details_bottom_row"

internal fun detailsLogoSize(title: Title): Float {
    val base = when {
        title.name.length <= 16 -> 120f
        title.name.length <= 28 -> 96f
        title.name.length <= 44 -> 78f
        else -> 64f
    }
    // Condensed scales optically by 1.2x, so cap it so even 2-line <=16-char Condensed titles clear BottomRow.
    return if (title.logoStyle == LogoStyle.Condensed) minOf(base, 96f) else base
}

private fun Modifier.detailsScrim(): Modifier = drawWithContent {
    drawContent()
    drawRect(
        Brush.horizontalGradient(
            0f to Color.Black.copy(alpha = 0.92f), 0.34f to Color.Black.copy(alpha = 0.8f),
            0.56f to Color.Black.copy(alpha = 0.35f), 0.74f to Color.Transparent,
        ),
    )
    drawRect(Brush.verticalGradient(0.38f to Color.Transparent, 0.6f to Color.Black.copy(alpha = 0.6f), 0.78f to Color.Black, 1f to Color.Black))
}

@Composable
fun DetailsScreen(state: DetailsState, watchState: WatchStateRepository, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        val details = state.details ?: return@Box
        val title = details.title
        Art(title.backdrop, 1280, 720, Modifier.fillMaxSize().detailsScrim())
        Hero(state, title, watchState)
        BottomRow(state)
        SourceSheet(state, title)
        PopupMenu(state.menu, state.focus, width = 420, Modifier.align(Alignment.BottomStart).padding(start = 80.px, bottom = 392.px))
    }
}

@Composable
private fun Hero(state: DetailsState, title: Title, watchState: WatchStateRepository) {
    val focus = state.focus
    val ratingChips = title.ratings.chips()
    val hasRatings = ratingChips.isNotEmpty()
    // When rating chips show, compact vertical spacing and 2-line synopsis keep Hero clear of
    // BottomRow (y = 706, with Season pill overhanging to y = 696) even for 2-line fallback titles.
    Column(Modifier.padding(start = 80.px, top = 132.px).width(1040.px).testTag(DETAILS_HERO_TEST_TAG)) {
        TitleLogo(title, detailsLogoSize(title), maxWidth = 1040, maxLines = 2)
        Row(
            Modifier.padding(top = (if (hasRatings) 18 else 26).px).wrapContentWidth(Alignment.Start, unbounded = true),
            horizontalArrangement = Arrangement.spacedBy(12.px),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VText(
                title.metaLine(title.year), 26,
                Modifier.padding(end = 8.px), weight = 600, color = VelvetColors.white(0.86f), maxLines = 1,
            )
            title.badges.forEach { Chip(it) }
            title.ageRating?.let { Chip(it) }
        }
        if (hasRatings) {
            Row(
                Modifier
                    .padding(top = 10.px)
                    .wrapContentWidth(Alignment.Start, unbounded = true)
                    .testTag(DETAILS_RATINGS_TEST_TAG),
                horizontalArrangement = Arrangement.spacedBy(10.px),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ratingChips.forEach { RatingChip(it) }
            }
        }
        VText(
            title.synopsis, 28,
            Modifier.padding(top = (if (hasRatings) 12 else 16).px).widthIn(max = 900.px),
            color = VelvetColors.white(0.82f), lineHeight = 1.4f,
            maxLines = if (hasRatings) 2 else 3,
        )
        Row(
            // The buttons may run past the text column, so an open label is never squeezed.
            Modifier
                .padding(top = (if (hasRatings) 24 else 28).px)
                .wrapContentWidth(Alignment.Start, unbounded = true)
                .testTag(DETAILS_BUTTONS_TEST_TAG),
            horizontalArrangement = Arrangement.spacedBy(16.px), verticalAlignment = Alignment.CenterVertically,
        ) {
            val play by focus.focusedState(BUTTONS, 0)
            val source by focus.focusedState(BUTTONS, 1)
            val list by focus.focusedState(BUTTONS, 2)
            val seen by focus.focusedState(BUTTONS, 3)
            val onList by watchState.watchlist.collectAsState()
            val verb = if (state.resumes) "Resume" else "Play"
            val cur = state.current
            val listed = title.id in onList
            val isWatched = state.watch.watched
            WhitePill(
                if (cur != null) "$verb S${cur.first} · E${cur.second}" else verb,
                VIcon.Play,
                play,
                Modifier.zoneItem(focus, BUTTONS, 0, "$verb ${title.name}", cur?.let { "S${it.first} · E${it.second}" }),
            )
            val chosen = state.sources.getOrNull(state.sourceIndex)
            GlassButton(
                source, Modifier.zoneItem(focus, BUTTONS, 1, "Choose source", chosen?.let { "${it.quality} ${it.dynamicRange}".trim() }),
                rest = if (state.sheetOpen) VelvetColors.white(0.3f) else VelvetColors.Glass, gap = 14,
            ) { ink ->
                VelvetIcon(VIcon.Source, 30, tint = ink)
                VText(
                    when {
                        chosen != null -> "Source · ${chosen.quality} ${chosen.dynamicRange}".trim()
                        state.sourcesLoaded -> "No sources found"
                        else -> "Finding sources…"
                    },
                    26, weight = 600, color = ink, maxLines = 1,
                )
                VelvetIcon(VIcon.ChevronRight, 26, stroke = 2.6f, tint = ink)
            }
            ActionButton(TitleAction.Watchlist, on = listed, focused = list, modifier = Modifier.zoneItem(focus, BUTTONS, 2, TitleAction.Watchlist.label(listed)))
            ActionButton(TitleAction.Watched, on = isWatched, focused = seen, modifier = Modifier.zoneItem(focus, BUTTONS, 3, TitleAction.Watched.label(isWatched)))
        }
    }
}

@Composable
private fun BottomRow(state: DetailsState) {
    val details = state.details ?: return
    val focus = state.focus
    Column(Modifier.offset(y = 706.px).testTag(DETAILS_BOTTOM_ROW_TEST_TAG)) {
        Row(Modifier.padding(start = 80.px).height(36.px).zIndex(1f), verticalAlignment = Alignment.CenterVertically) {
            if (state.isSeries) {
                val seasonFocused by focus.focusedState(SEASON, 0)
                val label = seasonLabel(state.season)
                // The pill is larger than the heading line; it overhangs by its padding.
                GlassButton(
                    seasonFocused, Modifier.offset(x = (-18).px).zoneItem(focus, SEASON, 0, label, "Choose season"), height = 56, rest = Color.Transparent, edged = false, gap = 10,
                    padding = PaddingValues(horizontal = 18.px),
                ) { ink ->
                    VText(label, 30, weight = 700, color = ink, letterSpacingEm = -0.01f, maxLines = 1)
                    VelvetIcon(VIcon.ChevronDown, 26, stroke = 2.6f, tint = ink)
                }
                VText("${state.episodes.size} episodes", 24, Modifier.padding(start = 4.px), weight = 500, color = VelvetColors.Dim, maxLines = 1)
            } else if (details.related.isNotEmpty()) {
                VText("More Like This", 30, weight = 700, letterSpacingEm = -0.01f, maxLines = 1)
            }
        }
        if (state.isSeries) {
            CardRow(
                state.episodes, focus, EPISODES, state.rowState, itemWidth = 316, key = { "${it.season}:${it.number}" },
                label = { "Episode ${it.number}, ${it.name}" },
                modifier = Modifier.padding(top = 22.px),
                stateDescription = { ep ->
                    val progress = state.episodeProgress(ep.number)
                    val parts = buildList {
                        ep.runtimeMinutes?.let { add(formatRuntime(it)) }
                        when {
                            progress != null -> com.velvet.ui.continueStateDescription(progress)?.let(::add)
                            state.isWatchedEpisode(ep.number) -> add("Watched")
                        }
                    }
                    parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
                },
            ) { ep, _, focused, _ ->
                val progress = state.episodeProgress(ep.number)
                WideCard(
                    ep.still, 316, 16, focused, restRing = progress != null,
                    overlay = {
                        when {
                            // No bar for an episode whose length is not known.
                            progress != null -> if (progress.remainingMinutes != null) ProgressBar(
                                progress.fraction,
                                Modifier.align(Alignment.BottomStart).padding(start = 16.px, end = 16.px, bottom = 14.px).fillMaxWidth(),
                            )
                            state.isWatchedEpisode(ep.number) -> Box(
                                Modifier.align(Alignment.TopEnd).padding(12.px).size(38.px).drawBehind { drawCircle(VelvetColors.black(0.6f)) },
                                contentAlignment = Alignment.Center,
                            ) { VelvetIcon(VIcon.Check, 22, stroke = 3f) }
                        }
                    },
                ) {
                    VText(
                        listOfNotNull("EPISODE ${ep.number}", ep.runtimeMinutes?.let { formatRuntime(it).uppercase() }).joinToString(" · "), 22, Modifier.padding(top = 14.px),
                        weight = 600, color = VelvetColors.Dim, letterSpacingEm = 0.05f, maxLines = 1,
                    )
                    VText(ep.name, 27, Modifier.padding(top = 4.px), weight = 700, maxLines = 1)
                }
            }
        } else {
            CardRow(
                details.related, focus, EPISODES, state.rowState, itemWidth = 316, key = { it.id }, label = { it.name },
                modifier = Modifier.padding(top = 22.px),
                stateDescription = { t -> listOfNotNull(t.year, t.kind.label).joinToString(" · ").ifEmpty { null } },
            ) { t, _, focused, _ ->
                WideCard(t.landscape, 316, 16, focused) {
                    VText(
                        listOfNotNull(t.year, t.kind.label).joinToString(" · ").uppercase(), 22, Modifier.padding(top = 14.px),
                        weight = 600, color = VelvetColors.Dim, letterSpacingEm = 0.05f, maxLines = 1,
                    )
                    VText(t.name, 27, Modifier.padding(top = 4.px), weight = 700, maxLines = 1)
                }
            }
        }
    }
}

/** Sources open as a sheet on the right; the backdrop stays full screen behind it. */
@Composable
private fun SourceSheet(state: DetailsState, title: Title) {
    val openState = animateFloatAsState(if (state.sheetOpen) 1f else 0f, Motion.page(), label = "sheet")
    // Composed only while open or sliding; the slide itself only moves a layer.
    val present by remember { derivedStateOf { openState.value > 0f } }
    if (!present && !state.sheetOpen) return
    val focus = state.focus
    Column(
        Modifier
            .offset(x = 1196.px, y = 92.px)
            .width(644.px)
            .graphicsLayer {
                alpha = openState.value
                translationX = 70.px.toPx() * (1f - openState.value)
            }
            .drawBehind {
                val r = 34.px.toPx()
                drawRoundRect(VelvetColors.Sheet, cornerRadius = CornerRadius(r, r))
                insetLine(r)
            }
            .padding(start = 20.px, end = 20.px, top = 34.px, bottom = 22.px),
    ) {
        VText("Choose Source", 32, Modifier.padding(horizontal = 20.px), weight = 700)
        val cur = state.current
        val sub = if (cur != null) {
            listOfNotNull(seasonLabel(cur.first), "Episode ${cur.second}", state.currentEpisodeName).joinToString(" · ")
        } else {
            listOfNotNull(title.year, title.runtimeMinutes?.let(::formatRuntime)).joinToString(" · ")
        }
        VText(sub, 23, Modifier.padding(start = 20.px, end = 20.px, top = 6.px, bottom = 18.px), color = VelvetColors.Dim, maxLines = 1)
        // Addons can return dozens of sources: seven show, the rest scroll.
        ColumnScroll(focus, SHEET, state.sheetState, pitch = 114, visible = SHEET_VISIBLE)
        LazyColumn(
            Modifier.height((114 * minOf(state.sources.size, SHEET_VISIBLE)).px), state = state.sheetState, userScrollEnabled = false,
        ) {
          items(state.sources.size) { i ->
            val s = state.sources[i]
            val focused by focus.focusedState(SHEET, i)
            ListRow(
                focused, minHeight = 108, corner = 22, scale = 1.045f, paddingH = 22,
                modifier = Modifier.padding(top = 6.px).height(108.px).zoneItem(
                    focus, SHEET, i, listOf(s.quality, s.dynamicRange, s.audio, s.sizeLabel, s.addonName).filter { it.isNotBlank() }.joinToString(", "),
                    if (i == state.sourceIndex) "Selected" else null,
                ),
            ) { ink, dim, p ->
                Column(Modifier.weight(1f)) {
                    VText(listOf(s.quality, s.dynamicRange).filter { it.isNotBlank() }.joinToString(" · "), 28, weight = 700, color = ink, maxLines = 1)
                    VText(listOf(s.audio, s.sizeLabel).filter { it.isNotBlank() }.joinToString(" · "), 22, Modifier.padding(top = 6.px), color = dim, maxLines = 1)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.px), verticalAlignment = Alignment.CenterVertically) {
                    if (i == state.sourceIndex) VelvetIcon(VIcon.Check, 30, stroke = 2.8f, tint = ink)
                    if (s.decodesToPcm) AmberTag("PCM 7.1", 20, p)
                    Box(
                        Modifier
                            .height(40.px)
                            .drawBehind {
                                val on = p()
                                drawRoundRect(
                                    if (on > 0.5f) VelvetColors.black(0.1f) else VelvetColors.white(0.12f),
                                    cornerRadius = CornerRadius(size.height / 2),
                                )
                            }
                            .padding(horizontal = 14.px),
                        contentAlignment = Alignment.Center,
                    ) { VText(s.addonName, 22, weight = 600, color = ink, maxLines = 1) }
                }
            }
          }
        }
    }
}
