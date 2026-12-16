package com.velvet.ui

import androidx.compose.runtime.*

enum class RemoteKey { Left, Right, Up, Down, Enter, Back, PlayPause, Play, Pause, FastForward, Rewind }

interface KeyTarget {
    fun onRemoteKey(key: RemoteKey): Boolean
    fun onRemoteKey(key: RemoteKey, repeatCount: Int, heldForMs: Long): Boolean = onRemoteKey(key)
    val okRepeats: Boolean get() = false
}

class Zone(
    val id: String,
    val count: () -> Int,
    val columns: Int = Int.MAX_VALUE,
    val fresh: Boolean = false,
    val enter: (() -> Int)? = null,
    val neighbors: (RemoteKey) -> List<String> = { emptyList() },
    val onEdge: ((RemoteKey) -> Boolean)? = null,
    val onFocus: ((Int) -> Unit)? = null,
    val onAct: (Int) -> Unit = {},
)

class ZoneFocus(zones: List<Zone>, start: String) {
    private var byId: Map<String, Zone> = zones.associateBy { it.id }
    private val lastIndex = mutableStateMapOf<String, Int>()
    var zoneId by mutableStateOf(start)
        private set
    var index by mutableIntStateOf(0)
        private set
    /** The zone focus was in before it moved to the current one. */
    var cameFrom by mutableStateOf<String?>(null)
        private set
    var trap: Set<String>? = null

    init { focus(start) }

    fun isFocused(zone: String, i: Int): Boolean = zoneId == zone && index == i
    fun selected(zone: String): Int = lastIndex[zone] ?: 0
    fun hasVisited(zone: String): Boolean = zone in lastIndex
    fun forget(zone: String) { lastIndex.remove(zone) }
    fun act() { byId[zoneId]?.onAct?.invoke(index) }

    fun setZones(zones: List<Zone>, fallback: String) {
        byId = zones.associateBy { it.id }
        val cur = byId[zoneId]
        when {
            cur == null || cur.count() == 0 -> focus(fallback)
            index >= cur.count() -> focus(zoneId, cur.count() - 1)
        }
    }

    fun focus(zone: String, i: Int? = null): Boolean {
        val z = byId[zone] ?: return false
        val n = z.count()
        if (n <= 0) return false
        val clamped = (i ?: lastIndex[zone]?.takeIf { !z.fresh } ?: z.enter?.invoke() ?: 0).coerceIn(0, n - 1)
        if (zone != zoneId) cameFrom = zoneId
        zoneId = zone; index = clamped; lastIndex[zone] = clamped
        z.onFocus?.invoke(clamped)
        return true
    }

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
                RemoteKey.Down -> j = if (i + cols < n) i + cols else if (i / cols < (n - 1) / cols) n - 1 else -1
                else -> Unit
            }
        }
        if (j >= 0) return focus(z.id, j)
        if (z.onEdge?.invoke(key) == true) return true
        val allowed = trap
        return z.neighbors(key).any { (allowed == null || it in allowed) && focus(it) }
    }

    fun handle(key: RemoteKey): Boolean = when (key) {
        RemoteKey.Enter -> { act(); true }
        RemoteKey.Left, RemoteKey.Right, RemoteKey.Up, RemoteKey.Down -> { move(key); true }
        else -> false
    }
}
