package jp.handwriting.note.editor

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasLongPressMenuTest {
    private val area = IntSize(1200, 800)
    private val menu = IntSize(220, 64)

    @Test fun placesMenuCenteredAboveAnchorWhenSpaceAllows() {
        val placement = calculateCanvasMenuPlacement(
            anchorX = 600f,
            anchorY = 400f,
            menuSize = menu,
            areaSize = area,
            gapPx = 24f,
            marginPx = 16f,
            topSafePx = 80f,
        )
        assertTrue(placement.placedAbove)
        assertEquals(490, placement.offset.x)
        assertEquals(312, placement.offset.y)
    }

    @Test fun flipsBelowAnchorNearTopEdge() {
        val placement = calculateCanvasMenuPlacement(
            anchorX = 600f,
            anchorY = 100f,
            menuSize = menu,
            areaSize = area,
            gapPx = 24f,
            marginPx = 16f,
            topSafePx = 80f,
        )
        assertFalse(placement.placedAbove)
        assertEquals(124, placement.offset.y)
    }

    @Test fun clampsHorizontallyInsideMargins() {
        val left = calculateCanvasMenuPlacement(20f, 400f, menu, area, gapPx = 24f, marginPx = 16f, topSafePx = 80f)
        val right = calculateCanvasMenuPlacement(1180f, 400f, menu, area, gapPx = 24f, marginPx = 16f, topSafePx = 80f)
        assertEquals(16, left.offset.x)
        assertEquals(area.width - menu.width - 16, right.offset.x)
    }
}
