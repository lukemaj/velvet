package com.velvet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ShadowGeometryTest {
    @Test
    fun posterCardPatchNeverSquishesCornersAndLeavesSymmetricPadding() {
        val spec = shadowPatchSpec(widthPx = 190f, heightPx = 285f, cornerPx = 16f, blurPx = 16)
        assertEquals(16, spec.cornerPx)
        assertEquals(32, spec.pad)
        // Fixed regions must fit within destination (rect + 2 * pad) on both axes.
        assertTrue(spec.sliceX * 2 <= 190 + spec.pad * 2)
        assertTrue(spec.sliceY * 2 <= 285 + spec.pad * 2)
        // Patch is symmetric around its stretch center.
        assertEquals(spec.sliceX * 2 + 2, spec.width)
        assertEquals(spec.sliceY * 2 + 2, spec.height)
    }

    @Test
    fun topBarPillOmitsVerticalStraightRunSoCapsDoNotSquish() {
        val spec = shadowPatchSpec(widthPx = 140f, heightPx = 60f, cornerPx = 30f, blurPx = 16)
        assertEquals(30, spec.cornerPx)
        assertTrue(spec.sliceX * 2 <= 140 + spec.pad * 2)
        assertEquals(spec.pad + 30, spec.sliceY)
        assertTrue(spec.sliceY * 2 <= 60 + spec.pad * 2)
    }

    @Test
    fun playerPillOmitsVerticalStraightRunAndMatchesSymmetricPad() {
        val spec = shadowPatchSpec(widthPx = 150f, heightPx = 72f, cornerPx = 36f, blurPx = 16)
        assertEquals(36, spec.cornerPx)
        assertEquals(32, spec.pad)
        assertTrue(spec.sliceX * 2 <= 150 + spec.pad * 2)
        assertEquals(spec.pad + 36, spec.sliceY)
        assertTrue(spec.sliceY * 2 <= 72 + spec.pad * 2)
    }

    @Test
    fun circleButtonClampsCornerAndFitsBothAxes() {
        val spec = shadowPatchSpec(widthPx = 76f, heightPx = 76f, cornerPx = 50f, blurPx = 16)
        assertEquals(38, spec.cornerPx)
        assertEquals(spec.pad + 38, spec.sliceX)
        assertEquals(spec.pad + 38, spec.sliceY)
        assertTrue(spec.sliceX * 2 <= 76 + spec.pad * 2)
        assertTrue(spec.sliceY * 2 <= 76 + spec.pad * 2)
    }

    @Test
    fun ninePatchChunkMatchesResPng9PatchLayout() {
        val chunk = ninePatchChunk(xDivStart = 48, xDivEnd = 50, yDivStart = 64, yDivEnd = 66)
        assertEquals(84, chunk.size)
        val buf = ByteBuffer.wrap(chunk).order(ByteOrder.nativeOrder())
        assertEquals(1.toByte(), buf.get(0)) // wasDeserialized
        assertEquals(2.toByte(), buf.get(1)) // numXDivs
        assertEquals(2.toByte(), buf.get(2)) // numYDivs
        assertEquals(9.toByte(), buf.get(3)) // numColors
        assertEquals(48, buf.getInt(32))
        assertEquals(50, buf.getInt(36))
        assertEquals(64, buf.getInt(40))
        assertEquals(66, buf.getInt(44))
        for (i in 0 until 9) {
            assertEquals(1, buf.getInt(48 + i * 4))
        }
    }

    @Test
    fun cardRowItemModifierRaisesFocusedItemAboveNeighbours() {
        fun zIndexOf(modifier: androidx.compose.ui.Modifier): Float? = modifier.foldIn(null as Float?) { acc, el ->
            if (el::class.java.simpleName == "ZIndexElement") {
                el::class.java.getDeclaredField("zIndex").apply { isAccessible = true }.getFloat(el)
            } else {
                acc
            }
        }
        val focus = ZoneFocus(listOf(Zone("row", count = { 2 })), "row")
        assertEquals(1f, zIndexOf(cardRowItemModifier(focus, "row", 0, "Focused", focused = true)))
        assertEquals(0f, zIndexOf(cardRowItemModifier(focus, "row", 1, "Next", focused = false)))
    }
}
