package com.velvet.player

/**
 * When the viewer first sees video after the startup cover is removed. A frame rendered while
 * covered becomes visible at the reveal; if audio playout (and so the reveal) came first, the
 * screen stays black until the first frame is rendered.
 */
internal object VideoVisibleClock {
    fun visibleAtNs(revealNs: Long, firstRenderNs: Long): Long = maxOf(revealNs, firstRenderNs)
}
