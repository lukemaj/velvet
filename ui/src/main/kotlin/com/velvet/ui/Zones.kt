package com.velvet.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class RemoteKey { Left, Right, Up, Down, Enter, Back, PlayPause, Play, Pause, FastForward, Rewind }

/** Whatever is on screen and takes the remote. Returns false to let the key go. */
interface KeyTarget {
    fun onRemoteKey(key: RemoteKey): Boolean

    /** Called for a key press or held repeat. [heldForMs] is 0 on the initial press. */
    fun onRemoteKey(key: RemoteKey, repeatCount: Int, heldForMs: Long): Boolean = onRemoteKey(key)

    /** True while holding OK should repeat, as on a keyboard's backspace. Elsewhere a held OK acts once. */
    val okRepeats: Boolean get() = false
}

/**
 * A group of items the D-pad moves through as one line or one column:
 * a row of cards, the tab bar, a menu.
 */
class Zone(
    val id: String,
    val count: () -> Int,
    /** 1 for a vertical list. A line by default. */
    val columns: Int = Int.MAX_VALUE,
    /** Always start at [enter] instead of the item last focused. */
    val fresh: Boolean = false,
    val enter: (() -> Int)? = null,
    /** Zones to try, in order, when the D-pad leaves this one in a direction. */
    val neighbors: (RemoteKey) -> List<String> = { emptyList() },
    /** Called at the zone's edge before [neighbors]. Return true when handled. */
    val onEdge: ((RemoteKey) -> Boolean)? = null,
    val onFocus: ((Int) -> Unit)? = null,
    val onAct: (Int) -> Unit = {},
)

/**
 * D-pad focus for one screen, as plain state: which zone, which item. The
 * screen draws focus from it and one key handler drives it, so movement is
 * the same on every device and never waits on a focus search.
 */
class ZoneFocus(zones: List<Zone>, start: String) {
    private var byId: Map<String, Zone> = zones.associateBy { it.id }
    private val lastIndex = mutableStateMapOf<String, Int>()

    var zoneId by mutableStateOf(start)
        private set
    var index by mutableIntStateOf(0)
        private set

    /** While set, focus cannot leave these zones: an open sheet or menu. */
    var trap: Set<String>? = null

    init {
        focus(start)
    }

    fun isFocused(zone: String, i: Int): Boolean = zoneId == zone && index == i

    /** The item a zone shows as current: focused now, or last focused. */
    fun selected(zone: String): Int = lastIndex[zone] ?: 0

    fun hasVisited(zone: String): Boolean = zone in lastIndex

    /** Replaces the zones, for a screen whose rows come and go. Keeps focus valid. */
    fun setZones(zones: List<Zone>, fallback: String) {
        byId = zones.associateBy { it.id }
        val current = byId[zoneId]
        if (current == null || current.count() == 0) {
            focus(fallback)
        } else if (index >= current.count()) {
            focus(zoneId, current.count() - 1)
        }
    }

    fun focus(zone: String, i: Int? = null): Boolean {
        val z = byId[zone] ?: return false
        val n = z.count()
        if (n <= 0) return false
        val wanted = i ?: lastIndex[zone]?.takeIf { !z.fresh } ?: z.enter?.invoke() ?: 0
        val clamped = wanted.coerceIn(0, n - 1)
        zoneId = zone
        index = clamped
        lastIndex[zone] = clamped
        z.onFocus?.invoke(clamped)
        return true
    }

    fun forget(zone: String) {
        lastIndex.remove(zone)
    }

    fun act() {
        byId[zoneId]?.onAct?.invoke(index)
    }

    /** Moves focus. Returns whether anything changed or was handled. */
    fun move(key: RemoteKey): Boolean {
        val z = byId[zoneId] ?: return false
        val n = z.count()
        val i = index
        var j = -1
        if (z.columns == Int.MAX_VALUE) {
            if (key == RemoteKey.Left && i > 0) j = i - 1
            if (key == RemoteKey.Right && i < n - 1) j = i + 1
        } else {
            val cols = z.columns
            val c = i % cols
            when (key) {
                RemoteKey.Left -> if (c > 0) j = i - 1
                RemoteKey.Right -> if (c < cols - 1 && i < n - 1) j = i + 1
                RemoteKey.Up -> if (i - cols >= 0) j = i - cols
                RemoteKey.Down -> j = when {
                    i + cols < n -> i + cols
                    i / cols < (n - 1) / cols -> n - 1
                    else -> -1
                }
                else -> Unit
            }
        }
        if (j >= 0) return focus(z.id, j)
        if (z.onEdge?.invoke(key) == true) return true
        val allowed = trap
        return z.neighbors(key).any { (allowed == null || it in allowed) && focus(it) }
    }

    /** D-pad and Enter. Back and media keys are the screen's own business. */
    fun handle(key: RemoteKey): Boolean = when (key) {
        RemoteKey.Enter -> { act(); true }
        RemoteKey.Left, RemoteKey.Right, RemoteKey.Up, RemoteKey.Down -> { move(key); true }
        else -> false
    }
}
