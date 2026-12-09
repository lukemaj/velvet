package com.velvet.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val MENU_ZONE = "menu"
private const val MENU_VISIBLE = 7

class MenuItem(val label: String, val detail: String? = null, val tag: String? = null, val enabled: Boolean = true)

/** An open pop-up list. The owner keeps one in state while the menu shows. */
/**
 * [selected] is the item that is in force now and carries the tick. [focused]
 * is where focus starts, which is the same item unless the owner points the
 * viewer at another one.
 */
class MenuModel(val title: String, val items: List<MenuItem>, val selected: Int, val focused: Int = selected, val onPick: (Int) -> Unit)

/**
 * A pop-up list as state: opening traps focus in the menu, closing gives it
 * back to where it was.
 */
class MenuHost(private val focus: () -> ZoneFocus) {
    var menu by mutableStateOf<MenuModel?>(null)
        private set
    private var returnTo: Pair<String, Int>? = null
    private var previousTrap: Set<String>? = null

    val zone = Zone(MENU_ZONE, count = { menu?.items?.size ?: 0 }, columns = 1, onAct = { i ->
        val current = menu
        val item = current?.items?.getOrNull(i)
        if (item == null || !item.enabled) return@Zone
        val pick = current.onPick
        close()
        pick.invoke(i)
    })

    val isOpen: Boolean get() = menu != null

    fun open(model: MenuModel) {
        val f = focus()
        returnTo = f.zoneId to f.index
        previousTrap = f.trap
        menu = model
        f.trap = setOf(MENU_ZONE)
        f.focus(MENU_ZONE, model.focused)
    }

    fun close() {
        if (menu == null) return
        val f = focus()
        menu = null
        f.trap = previousTrap
        f.forget(MENU_ZONE)
        returnTo?.let { (zone, i) -> f.focus(zone, i) }
    }
}

/** Draws [host]'s menu, in the sheet's material. Place it with [modifier]. */
@Composable
fun PopupMenu(host: MenuHost, focus: ZoneFocus, width: Int, modifier: Modifier = Modifier) {
    // Keep the last model through the exit animation.
    var shown by remember { mutableStateOf<MenuModel?>(null) }
    host.menu?.let { shown = it }
    AnimatedVisibility(
        visible = host.isOpen,
        modifier = modifier.zIndex(40f),
        enter = fadeIn(tween(180)) + slideInVertically(tween(180, easing = Motion.Ease)) { it / 12 },
        exit = fadeOut(tween(180)) + slideOutVertically(tween(180, easing = Motion.Ease)) { it / 12 },
    ) {
        val model = shown ?: return@AnimatedVisibility
        Column(
            Modifier
                .width(width.px)
                .drawBehind {
                    val r = 30.px.toPx()
                    drawRoundRect(VelvetColors.Menu, cornerRadius = CornerRadius(r, r))
                    insetLine(r)
                }
                .padding(start = 14.px, end = 14.px, top = 26.px, bottom = 14.px),
        ) {
            VText(model.title, 28, Modifier.padding(start = 20.px, end = 20.px, bottom = 12.px), weight = 700)
            // A long list (every source an addon found) scrolls inside the menu.
            val listState = remember(model) { LazyListState((model.focused - MENU_VISIBLE / 2).coerceAtLeast(0)) }
            ColumnScroll(focus, MENU_ZONE, listState, pitch = 84, visible = MENU_VISIBLE)
            LazyColumn(
                Modifier.height((84 * minOf(model.items.size, MENU_VISIBLE)).px), state = listState, userScrollEnabled = false,
            ) {
              items(model.items.size) { i ->
                val item = model.items[i]
                val focused by focus.focusedState(MENU_ZONE, i)
                ListRow(
                    focused, minHeight = 84, corner = 20, scale = 1.03f, paddingH = 20,
                    modifier = Modifier.height(84.px).zoneItem(
                        focus, MENU_ZONE, i, listOfNotNull(item.label, item.detail).joinToString(", "), if (i == model.selected) "Selected" else null,
                    ),
                ) { ink, dim, p ->
                    val labelColor = if (item.enabled) ink else dim
                    Box(Modifier.width(30.px)) {
                        if (i == model.selected) VelvetIcon(VIcon.Check, 28, stroke = 3f, tint = labelColor)
                    }
                    Column(Modifier.weight(1f).padding(start = 16.px)) {
                        VText(item.label, 26, weight = 700, color = labelColor, maxLines = 1)
                        if (item.detail != null) VText(item.detail, 21, Modifier.padding(top = 2.px), color = dim, maxLines = 1)
                    }
                    if (item.tag != null) AmberTag(item.tag, 20, p)
                }
              }
            }
        }
    }
}

/** A list row that turns white on focus. [content] gets ink, dim ink and the focus progress. */
@Composable
fun ListRow(
    focused: Boolean,
    minHeight: Int,
    corner: Int,
    scale: Float,
    paddingH: Int,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.(ink: ColorProducer, dim: ColorProducer, progress: () -> Float) -> Unit,
) {
    val p by focusProgress(focused)
    val ink = remember { ColorProducer { focusInk(p) } }
    val dim = remember { ColorProducer { lerp(VelvetColors.Dim, VelvetColors.black(0.66f), p) } }
    Row(
        modifier
            .fillMaxWidth()
            .zIndex(if (focused) 1f else 0f)
            .lift({ p }, scale)
            .heightIn(min = minHeight.px)
            .drawBehind {
                if (p > 0.01f) {
                    val r = corner.px.toPx()
                    softShadow(r, p * 0.8f)
                    drawRoundRect(Color.White.copy(alpha = p), cornerRadius = CornerRadius(r, r))
                }
            }
            .padding(horizontal = paddingH.px, vertical = 10.px),
        verticalAlignment = Alignment.CenterVertically,
        content = { content(ink, dim) { p } },
    )
}

/** The amber "PCM 7.1" marker; darkens on a white (focused) row. */
@Composable
fun AmberTag(label: String, textSize: Int, progress: () -> Float, modifier: Modifier = Modifier) {
    val color = remember { ColorProducer { lerp(VelvetColors.Amber, VelvetColors.AmberOnWhite, progress()) } }
    Box(
        modifier
            .drawBehind {
                val w = 2.px.toPx()
                val r = 8.px.toPx()
                drawRoundRect(color(), Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(r, r), style = Stroke(w))
            }
            .padding(horizontal = 10.px, vertical = 5.px),
    ) {
        VText(label, textSize, weight = 700, color = color, letterSpacingEm = 0.03f, maxLines = 1)
    }
}

/** A short message at the bottom of the screen. */
class ToastState(private val scope: CoroutineScope) {
    var message by mutableStateOf("")
        private set
    var visible by mutableStateOf(false)
        private set
    private var job: Job? = null

    fun show(text: String) {
        message = text
        visible = true
        job?.cancel()
        job = scope.launch {
            delay(1700)
            visible = false
        }
    }
}

@Composable
fun Toast(state: ToastState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().padding(bottom = 64.px).zIndex(60f), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible = state.visible,
            enter = fadeIn(tween(200)) + slideInVertically(tween(200)) { it / 3 },
            exit = fadeOut(tween(200)) + slideOutVertically(tween(200)) { it / 3 },
        ) {
            Row(
                Modifier
                    .drawBehind {
                        val r = size.height / 2
                        drawRoundRect(Color(44, 44, 50, 247), cornerRadius = CornerRadius(r, r))
                        insetLine(r)
                    }
                    .padding(horizontal = 30.px, vertical = 16.px),
                horizontalArrangement = Arrangement.Center,
            ) {
                VText(state.message, 24, weight = 600, maxLines = 1)
            }
        }
    }
}
