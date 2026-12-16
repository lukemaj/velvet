package com.velvet.feature.details

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.zIndex
import com.velvet.feature.api.CastInfo
import com.velvet.feature.api.LogoStyle
import com.velvet.feature.api.Title
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.formatRuntime
import com.velvet.ui.*

private const val SHEET_VISIBLE = 7
internal const val DETAILS_HERO_TEST_TAG = "details_hero"
internal const val DETAILS_RATINGS_TEST_TAG = "details_ratings"
internal const val DETAILS_BUTTONS_TEST_TAG = "details_buttons"
internal const val DETAILS_BOTTOM_ROW_TEST_TAG = "details_bottom_row"
internal const val DETAILS_CAST_TEST_TAG = "details_cast"

/** Where the row under the buttons starts, and how far down the cast row goes when that row is taken. */
private const val BOTTOM_TOP = 706
private const val MAIN_ROW_PITCH = 356
private const val CAST_CARD_W = 150
private const val CAST_PHOTO_H = 200
private const val NAME_CARD_W = 300

internal fun detailsLogoSize(title: Title): Float {
    val base = when {
        title.name.length <= 16 -> 120f
        title.name.length <= 28 -> 96f
        title.name.length <= 44 -> 78f
        else -> 64f
    }
    return if (title.logoStyle == LogoStyle.Condensed) minOf(base, 96f) else base
}

private const val DETAILS_BACKDROP_HEIGHT = 848
private const val DETAILS_BACKDROP_HEIGHT_FRACTION = DETAILS_BACKDROP_HEIGHT / 1080f

@Composable
fun DetailsScreen(state: DetailsState, watchState: WatchStateRepository, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize()) {
        val details = state.details ?: return@Box
        val title = details.title
        Art(
            title.backdrop, 960, 540,
            Modifier.fillMaxWidth().height(DETAILS_BACKDROP_HEIGHT.px),
            contentScale = ContentScale.FillBounds,
            scrim = ArtScrim.Details(DETAILS_BACKDROP_HEIGHT_FRACTION),
        )
        val onCast by remember(state) { derivedStateOf { state.focus.zoneId == CAST } }
        val shift by animateFloatAsState(if (onCast && state.hasMainRow) MAIN_ROW_PITCH.toFloat() else 0f, Motion.page(), label = "page")
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = -shift.px.toPx() }) {
            Hero(state, title, watchState)
            BottomRow(state)
            CastRow(state, top = BOTTOM_TOP + if (state.hasMainRow) MAIN_ROW_PITCH else 0)
        }
        SourceSheet(state, title)
        PopupMenu(state.menu, state.focus, width = 420, Modifier.align(Alignment.BottomStart).padding(start = 80.px, bottom = 392.px))
    }
}

@Composable
private fun Hero(state: DetailsState, title: Title, watchState: WatchStateRepository) {
    val focus = state.focus
    val ratingChips = title.ratings.chips()
    val hasRatings = ratingChips.isNotEmpty()
    Column(Modifier.padding(start = 80.px, top = 132.px).width(1040.px).testTag(DETAILS_HERO_TEST_TAG)) {
        TitleLogo(title, detailsLogoSize(title), maxWidth = 1040, maxLines = 2)
        Row(
            Modifier.padding(top = (if (hasRatings) 18 else 26).px).wrapContentWidth(Alignment.Start, unbounded = true),
            horizontalArrangement = Arrangement.spacedBy(12.px), verticalAlignment = Alignment.CenterVertically,
        ) {
            VText(title.metaLine(title.year), 26, Modifier.padding(end = 8.px), weight = 600, color = VelvetColors.white(0.86f), maxLines = 1)
            title.badges.forEach { Chip(it) }
            title.ageRating?.let { Chip(it) }
        }
        if (hasRatings) {
            Row(
                Modifier.padding(top = 10.px).wrapContentWidth(Alignment.Start, unbounded = true).testTag(DETAILS_RATINGS_TEST_TAG),
                horizontalArrangement = Arrangement.spacedBy(10.px), verticalAlignment = Alignment.CenterVertically,
            ) { ratingChips.forEach { RatingChip(it) } }
        }
        VText(
            title.synopsis, 28, Modifier.padding(top = (if (hasRatings) 12 else 16).px).widthIn(max = 900.px),
            color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = if (hasRatings) 2 else 3,
        )
        Row(
            Modifier.padding(top = (if (hasRatings) 24 else 28).px).wrapContentWidth(Alignment.Start, unbounded = true).testTag(DETAILS_BUTTONS_TEST_TAG),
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
                if (cur != null) "$verb S${cur.first} · E${cur.second}" else verb, VIcon.Play, play,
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
    Column(Modifier.offset(y = BOTTOM_TOP.px).testTag(DETAILS_BOTTOM_ROW_TEST_TAG)) {
        Row(Modifier.padding(start = 80.px).height(36.px).zIndex(1f), verticalAlignment = Alignment.CenterVertically) {
            if (state.isSeries) {
                val seasonFocused by focus.focusedState(SEASON, 0)
                val label = seasonLabel(state.season)
                GlassButton(
                    seasonFocused, Modifier.offset(x = (-18).px).zoneItem(focus, SEASON, 0, label, "Choose season"),
                    height = 56, rest = Color.Transparent, edged = false, gap = 10, padding = PaddingValues(horizontal = 18.px),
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
                label = { "Episode ${it.number}, ${it.name}" }, modifier = Modifier.padding(top = 22.px),
                stateDescription = { ep ->
                    val progress = state.episodeProgress(ep.number)
                    buildList {
                        ep.runtimeMinutes?.let { add(formatRuntime(it)) }
                        when {
                            progress != null -> continueStateDescription(progress)?.let(::add)
                            state.isWatchedEpisode(ep.number) -> add("Watched")
                        }
                    }.takeIf { it.isNotEmpty() }?.joinToString(", ")
                },
            ) { ep, _, focused, _ ->
                val progress = state.episodeProgress(ep.number)
                WideCard(
                    ep.still, 316, 16, focused, restRing = progress != null,
                    overlay = {
                        when {
                            progress != null -> if (progress.remainingMinutes != null) ProgressBar(
                                progress.fraction, Modifier.align(Alignment.BottomStart).padding(start = 16.px, end = 16.px, bottom = 14.px).fillMaxWidth(),
                            )
                            state.isWatchedEpisode(ep.number) -> Box(
                                Modifier.align(Alignment.TopEnd).padding(12.px).size(38.px).drawBehind { drawCircle(VelvetColors.black(0.6f)) },
                                contentAlignment = Alignment.Center,
                            ) { VelvetIcon(VIcon.Check, 22, stroke = 3f) }
                        }
                    },
                ) {
                    VText(
                        listOfNotNull("EPISODE ${ep.number}", ep.runtimeMinutes?.let { formatRuntime(it).uppercase() }).joinToString(" · "),
                        22, Modifier.padding(top = 14.px), weight = 600, color = VelvetColors.Dim, letterSpacingEm = 0.05f, maxLines = 1,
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

@Composable
private fun CastRow(state: DetailsState, top: Int) {
    val cast = state.cast ?: return
    val focus = state.focus
    Column(Modifier.offset(y = top.px).testTag(DETAILS_CAST_TEST_TAG)) {
        VText("Cast", 30, Modifier.padding(start = 80.px).height(36.px).zIndex(1f), weight = 700, letterSpacingEm = -0.01f, maxLines = 1)
        when (cast) {
            is CastInfo.Credited -> CardRow(
                remember(cast) { cast.people.withIndex().toList() }, focus, CAST, state.castRowState, itemWidth = CAST_CARD_W,
                key = { it.index }, label = { it.value.name }, modifier = Modifier.padding(top = 22.px),
                stateDescription = { (_, p) -> listOfNotNull(p.character, "Guest star".takeIf { p.guestStar }).joinToString(", ").ifEmpty { null } },
            ) { person, _, focused, _ -> CastCard(person.value, focused, width = CAST_CARD_W, photoHeight = CAST_PHOTO_H, roleLines = 1) }
            is CastInfo.NamesOnly -> CardRow(
                remember(cast) { cast.names.withIndex().toList() }, focus, CAST, state.castRowState, itemWidth = NAME_CARD_W,
                key = { it.index }, label = { it.value }, modifier = Modifier.padding(top = 22.px), gap = 24,
            ) { name, _, focused, _ -> CastNameCard(name.value, focused, width = NAME_CARD_W) }
        }
    }
}

@Composable
private fun SourceSheet(state: DetailsState, title: Title) {
    val openState = animateFloatAsState(if (state.sheetOpen) 1f else 0f, Motion.page(), label = "sheet")
    val present by remember { derivedStateOf { openState.value > 0f } }
    if (!present && !state.sheetOpen) return
    val focus = state.focus
    Column(
        Modifier
            .offset(x = 1196.px, y = 92.px)
            .width(644.px)
            .graphicsLayer { alpha = openState.value; translationX = 70.px.toPx() * (1f - openState.value) }
            .drawBehind { val r = 34.px.toPx(); drawRoundRect(VelvetColors.Sheet, cornerRadius = CornerRadius(r, r)); insetLine(r) }
            .padding(start = 20.px, end = 20.px, top = 34.px, bottom = 22.px),
    ) {
        VText("Choose Source", 32, Modifier.padding(horizontal = 20.px), weight = 700)
        val cur = state.current
        val sub = if (cur != null) listOfNotNull(seasonLabel(cur.first), "Episode ${cur.second}", state.currentEpisodeName).joinToString(" · ")
        else listOfNotNull(title.year, title.runtimeMinutes?.let(::formatRuntime)).joinToString(" · ")
        VText(sub, 23, Modifier.padding(start = 20.px, end = 20.px, top = 6.px, bottom = 18.px), color = VelvetColors.Dim, maxLines = 1)
        ColumnScroll(focus, SHEET, state.sheetState, pitch = 114, visible = SHEET_VISIBLE)
        LazyColumn(Modifier.height((114 * minOf(state.sources.size, SHEET_VISIBLE)).px), state = state.sheetState, userScrollEnabled = false) {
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
                                    drawRoundRect(if (p() > 0.5f) VelvetColors.black(0.1f) else VelvetColors.white(0.12f), cornerRadius = CornerRadius(size.height / 2))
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
