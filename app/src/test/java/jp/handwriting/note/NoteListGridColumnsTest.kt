package jp.handwriting.note

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteListGridColumnsTest {
    @Test fun usesConfiguredMaxColumnsWhenSpaceAllows() {
        assertEquals(4, calculateGridColumnCount(availableSizePx = 640, spacingPx = 12, maxColumns = 4, minCellWidthPx = 96))
        assertEquals(6, calculateGridColumnCount(availableSizePx = 976, spacingPx = 12, maxColumns = 6, minCellWidthPx = 96))
        assertEquals(1, calculateGridColumnCount(availableSizePx = 976, spacingPx = 12, maxColumns = 1, minCellWidthPx = 96))
    }

    @Test fun clampsToFitMinimumCellWidthOnNarrowScreens() {
        // 360px with 12px spacing and 96px minimum cell width fits 3 columns: 96*3 + 12*2 = 312 <= 360, 4 columns need 420.
        assertEquals(3, calculateGridColumnCount(availableSizePx = 360, spacingPx = 12, maxColumns = 6, minCellWidthPx = 96))
        assertEquals(2, calculateGridColumnCount(availableSizePx = 250, spacingPx = 12, maxColumns = 6, minCellWidthPx = 96))
    }

    @Test fun alwaysReturnsAtLeastOneColumn() {
        assertEquals(1, calculateGridColumnCount(availableSizePx = 50, spacingPx = 12, maxColumns = 4, minCellWidthPx = 96))
        assertEquals(1, calculateGridColumnCount(availableSizePx = 0, spacingPx = 12, maxColumns = 0, minCellWidthPx = 96))
    }

    @Test fun twoPaneListRequiresListModeFoldersAndSufficientWidth() {
        assertTrue(shouldUseTwoPaneList(isGrid = false, availableWidthDp = LIST_TWO_PANE_MIN_WIDTH_DP, hasFolders = true))
        assertTrue(shouldUseTwoPaneList(isGrid = false, availableWidthDp = 1024f, hasFolders = true))
        assertFalse(shouldUseTwoPaneList(isGrid = false, availableWidthDp = LIST_TWO_PANE_MIN_WIDTH_DP - 1f, hasFolders = true))
        assertFalse(shouldUseTwoPaneList(isGrid = false, availableWidthDp = 1024f, hasFolders = false))
        assertFalse(shouldUseTwoPaneList(isGrid = true, availableWidthDp = 1024f, hasFolders = true))
    }

    @Test fun folderPaneWidthIsClampedForCompactAndWideScreens() {
        assertEquals(220f, calculateFolderPaneWidthDp(600f), 0.01f)
        assertEquals(256f, calculateFolderPaneWidthDp(800f), 0.01f)
        assertEquals(320f, calculateFolderPaneWidthDp(1280f), 0.01f)
    }

    @Test fun folderDragActionDistinguishesMoveIntoAndReorderInGridAndList() {
        val bounds = Rect(left = 100f, top = 200f, right = 300f, bottom = 300f)
        // Grid forward (index 0 -> 1): left approach edge is NONE, center is MOVE_INTO, right/bottom edge is REORDER.
        assertEquals(FolderDragAction.NONE, resolveFolderDragAction(Offset(110f, 250f), bounds, grid = true, fromIndex = 0, toIndex = 1))
        assertEquals(FolderDragAction.MOVE_INTO, resolveFolderDragAction(Offset(200f, 250f), bounds, grid = true, fromIndex = 0, toIndex = 1))
        assertEquals(FolderDragAction.REORDER, resolveFolderDragAction(Offset(280f, 250f), bounds, grid = true, fromIndex = 0, toIndex = 1))
        assertEquals(FolderDragAction.REORDER, resolveFolderDragAction(Offset(200f, 290f), bounds, grid = true, fromIndex = 0, toIndex = 1))
        // Grid backward (index 1 -> 0): right approach edge is NONE, center is MOVE_INTO, left/top edge is REORDER.
        assertEquals(FolderDragAction.NONE, resolveFolderDragAction(Offset(290f, 250f), bounds, grid = true, fromIndex = 1, toIndex = 0))
        assertEquals(FolderDragAction.MOVE_INTO, resolveFolderDragAction(Offset(200f, 250f), bounds, grid = true, fromIndex = 1, toIndex = 0))
        assertEquals(FolderDragAction.REORDER, resolveFolderDragAction(Offset(110f, 250f), bounds, grid = true, fromIndex = 1, toIndex = 0))
        assertEquals(FolderDragAction.REORDER, resolveFolderDragAction(Offset(200f, 210f), bounds, grid = true, fromIndex = 1, toIndex = 0))
        // List forward (index 0 -> 1): top edge is NONE, center is MOVE_INTO, bottom edge is REORDER.
        assertEquals(FolderDragAction.NONE, resolveFolderDragAction(Offset(200f, 210f), bounds, grid = false, fromIndex = 0, toIndex = 1))
        assertEquals(FolderDragAction.MOVE_INTO, resolveFolderDragAction(Offset(200f, 250f), bounds, grid = false, fromIndex = 0, toIndex = 1))
        assertEquals(FolderDragAction.REORDER, resolveFolderDragAction(Offset(200f, 290f), bounds, grid = false, fromIndex = 0, toIndex = 1))
        // List backward (index 1 -> 0): bottom edge is NONE, center is MOVE_INTO, top edge is REORDER.
        assertEquals(FolderDragAction.NONE, resolveFolderDragAction(Offset(200f, 290f), bounds, grid = false, fromIndex = 1, toIndex = 0))
        assertEquals(FolderDragAction.MOVE_INTO, resolveFolderDragAction(Offset(200f, 250f), bounds, grid = false, fromIndex = 1, toIndex = 0))
        assertEquals(FolderDragAction.REORDER, resolveFolderDragAction(Offset(200f, 210f), bounds, grid = false, fromIndex = 1, toIndex = 0))
    }
}
