package jp.handwriting.note.editor

import org.junit.Assert.*
import org.junit.Test

class OrderedEditsTest {
    @Test fun saveSnapshotSelectsChangedIdsInOrderWithoutReadingLaterEdits() {
        val doc = OrderedEdits<String>()
        doc.restore((1L..1000L).map { OrderedEdits.Entry(it, "original $it") })
        val captured = doc.indexedSnapshot()
        doc.delete(setOf(12L, 30L))
        val added = doc.reserveStroke()
        doc.resolveStroke(added, "new")

        val sparse = setOf(900L, added, 12L)
        assertEquals(listOf(12L, 900L), captured.selected(sparse).map { it.id })
        assertEquals(listOf(900L, added), doc.indexedSnapshot().selected(sparse).map { it.id })
        val many = (1000L downTo 1L step 3).toSet()
        assertEquals(captured.filter { it.id in many }, captured.selected(many))
        assertTrue(captured.selected(emptySet()).isEmpty())
    }

    @Test fun externalAppendSurvivesLocalUndoAndRedo() {
        val doc = OrderedEdits<String>()
        doc.addAll(listOf("local"))
        doc.appendExternal(listOf(OrderedEdits.Entry(2, "remote")), 3)
        doc.undo(); assertEquals(listOf("remote"), doc.entries.toList())
        doc.redo(); assertEquals(listOf("local", "remote"), doc.entries.toList())
        assertEquals(3L, doc.nextEntryId)
    }
    @Test fun pastedGroupPreservesOrderAndIsOneUndoStep() {
        val doc = OrderedEdits<String>()
        doc.addAll(listOf("existing"))
        val ids = doc.addAll(listOf("copied A", "copied B"))
        assertEquals(listOf(2L, 3L), ids)
        assertEquals(listOf("existing", "copied A", "copied B"), doc.entries.toList())
        doc.undo(); assertEquals(listOf("existing"), doc.entries.toList())
        doc.redo(); assertEquals(listOf("existing", "copied A", "copied B"), doc.entries.toList())
        val revision = doc.revision
        assertTrue(doc.addAll(emptyList()).isEmpty()); assertEquals(revision, doc.revision)
    }
    private fun OrderedEdits<String>.add(value: String) = reserveStroke().also { resolveStroke(it, value) }
    @Test fun lassoMoveKeepsDrawingOrderAndUndoesAllSelectedStrokesTogether() {
        val doc = OrderedEdits<String>()
        val a = doc.add("A"); doc.add("B"); val c = doc.add("C")
        val next = doc.nextEntryId
        doc.replace(mapOf(c to "C moved", a to "A moved"))
        assertEquals(next, doc.nextEntryId)
        assertEquals(listOf("A moved", "B", "C moved"), doc.entries.toList())
        doc.undo(); assertEquals(listOf("A", "B", "C"), doc.entries.toList())
        doc.redo(); assertEquals(listOf("A moved", "B", "C moved"), doc.entries.toList())
        doc.delete(setOf(a, c)); assertEquals(listOf("B"), doc.entries.toList())
        doc.undo(); assertEquals(listOf("A moved", "B", "C moved"), doc.entries.toList())
    }
    @Test fun replacementsRefreshIndexInBothDirectionsAndDoNotChangeHistoryForNoOps() {
        val doc = OrderedEdits<String>(); val index = mutableMapOf<Long, String>()
        doc.onContentChange = { added, removed -> removed.forEach { index.remove(it.id) }; added.forEach { index[it.id] = it.value } }
        val a = doc.add("A")
        doc.replace(mapOf(a to "moved")); assertEquals(mapOf(a to "moved"), index)
        doc.undo(); assertEquals(mapOf(a to "A"), index)
        doc.replace(mapOf(a to "A")); doc.delete(emptySet()); assertTrue(doc.canRedo)
        doc.redo(); assertEquals(mapOf(a to "moved"), index)
    }
    @Test fun movesCannotOvertakePendingInkOrReferToMissingStrokes() {
        val doc = OrderedEdits<String>(); val a = doc.add("A"); val pending = doc.reserveStroke()
        assertThrows(IllegalStateException::class.java) { doc.replace(mapOf(a to "moved")) }
        assertThrows(IllegalStateException::class.java) { doc.delete(setOf(a)) }
        doc.cancelStroke(pending)
        assertThrows(IllegalArgumentException::class.java) { doc.replace(mapOf(999L to "missing")) }
        assertEquals(listOf("A"), doc.entries.toList())
    }

    @Test fun delayedInkCallbacksKeepStrokeOrder() {
        val doc = OrderedEdits<String>()
        val a = doc.reserveStroke()
        val b = doc.reserveStroke()
        doc.resolveStroke(b, "B")
        assertTrue(doc.entries.isEmpty())
        assertFalse(doc.canUndo)
        doc.resolveStroke(a, "A")
        assertEquals(listOf("A", "B"), doc.entries.toList())
        doc.undo()
        assertEquals(listOf("A"), doc.entries.toList())
    }

    @Test fun delayedStrokePreparationSeesOnlyEarlierEditsAndIsNotRerunOnRedo() {
        val doc = OrderedEdits<String>()
        val heading = doc.reserveStroke()
        val underline = doc.reserveStroke()
        val laterInk = doc.reserveStroke()
        var prepared = 0
        doc.resolveStroke(laterInk, "later ink")
        doc.resolveStroke(underline, "underline") { line ->
            prepared++
            assertEquals(listOf("heading"), doc.entries.toList())
            "$line marked"
        }
        assertEquals(0, prepared)
        doc.resolveStroke(heading, "heading")
        assertEquals(listOf("heading", "underline marked", "later ink"), doc.entries.toList())
        repeat(2) { doc.undo() }
        doc.redo()
        assertEquals(listOf("heading", "underline marked"), doc.entries.toList())
        assertEquals(1, prepared)
    }
    @Test fun eraserWaitsForPendingInkAndIsOneUndoOperation() {
        val doc = OrderedEdits<String>()
        doc.add("A")
        val pending = doc.reserveStroke()
        val eraser = doc.beginErase()
        doc.erase(eraser) { it == "A" || it == "B" }
        doc.endErase(eraser)
        doc.resolveStroke(pending, "B")
        assertTrue(doc.entries.isEmpty())
        doc.undo()
        assertEquals(listOf("A", "B"), doc.entries.toList())
        doc.redo()
        assertTrue(doc.entries.isEmpty())
    }
    @Test fun canceledEraseRestoresZOrderAndKeepsRedo() {
        val doc = OrderedEdits<String>()
        doc.add("A"); doc.add("B"); doc.add("C")
        doc.undo()
        val erase = doc.beginErase()
        doc.erase(erase) { it == "A" }
        assertEquals(listOf("B"), doc.entries.toList())
        doc.endErase(erase, canceled = true)
        assertEquals(listOf("A", "B"), doc.entries.toList())
        doc.redo()
        assertEquals(listOf("A", "B", "C"), doc.entries.toList())
    }
    @Test fun newEditAfterUndoClearsRedoButEmptyEraseDoesNot() {
        val doc = OrderedEdits<String>()
        doc.add("A"); doc.undo()
        val empty = doc.beginErase()
        doc.erase(empty) { true }; doc.endErase(empty)
        assertTrue(doc.canRedo)
        doc.add("B")
        assertFalse(doc.canRedo)
    }
    @Test fun canceledStrokeUnblocksLaterOperationsWithoutAddingUndo() {
        val doc = OrderedEdits<String>()
        val canceled = doc.reserveStroke()
        doc.add("A")
        doc.cancelStroke(canceled)
        assertEquals(listOf("A"), doc.entries.toList())
        doc.undo()
        assertFalse(doc.canUndo)
        assertTrue(doc.entries.isEmpty())
    }
    @Test fun multipleEraserSamplesRemainOneOperation() {
        val doc = OrderedEdits<String>()
        doc.add("A"); doc.add("B"); doc.add("C")
        val erase = doc.beginErase()
        doc.erase(erase) { it == "A" }; doc.erase(erase) { it == "C" }
        assertFalse(doc.canUndo)
        doc.endErase(erase)
        doc.undo()
        assertEquals(listOf("A", "B", "C"), doc.entries.toList())
    }
    @Test fun oldestHistoryIsReleasedAtLimit() {
        val doc = OrderedEdits<String>(historyLimit = 2)
        doc.add("A"); doc.add("B"); doc.add("C")
        doc.undo(); doc.undo(); doc.undo()
        assertEquals(listOf("A"), doc.entries.toList())
    }

    @Test fun defaultLimitKeeps128UndoAndRedoSteps() {
        val doc = OrderedEdits<String>()
        val strokes = List(130) { "stroke $it" }
        strokes.forEach { doc.add(it) }
        repeat(129) { doc.undo() }
        assertEquals(strokes.take(2), doc.entries.toList())
        assertFalse(doc.canUndo)
        repeat(129) { doc.redo() }
        assertEquals(strokes, doc.entries.toList())
        assertFalse(doc.canRedo)
    }

    @Test fun reducingLimitKeepsTheClosestUndoAndRedoStepsWithinOneCapacity() {
        val doc = OrderedEdits<String>()
        listOf("A", "B", "C", "D").forEach { doc.add(it) }
        doc.undo()
        doc.undo()
        doc.redo()

        doc.historyLimit = 2
        assertTrue(doc.canUndo)
        assertTrue(doc.canRedo)
        doc.historyLimit = 1
        assertTrue(doc.canUndo)
        assertFalse(doc.canRedo)
        doc.undo()
        assertEquals(listOf("A", "B"), doc.entries.toList())
        assertFalse(doc.canUndo)
        doc.redo()
        assertEquals(listOf("A", "B", "C"), doc.entries.toList())
    }

    @Test fun zeroLimitDisablesHistoryWithoutDisablingEdits() {
        val doc = OrderedEdits<String>()
        doc.add("A")
        doc.add("B")
        doc.undo()
        doc.historyLimit = 0
        assertFalse(doc.canUndo)
        assertFalse(doc.canRedo)

        val beforeAdd = doc.revision
        doc.add("C")
        assertEquals(beforeAdd + 1, doc.revision)
        assertFalse(doc.canUndo)
        doc.historyLimit = 2
        doc.add("D")
        doc.undo()
        assertEquals(listOf("A", "C"), doc.entries.toList())
        assertFalse(doc.canUndo)
    }

    @Test fun restorePreservesIdsAndNextIdWithoutSharingUndoBetweenNotebooks() {
        val doc = OrderedEdits<String>()
        doc.add("old note")
        doc.restore(listOf(OrderedEdits.Entry(12, "loaded")), next = 50)
        assertFalse(doc.canUndo)
        assertEquals(50L, doc.reserveStroke())
        assertEquals(listOf(OrderedEdits.Entry(12, "loaded")), doc.snapshot())
    }
    @Test fun eraserCandidateQueryRunsAfterDelayedStrokeHasEnteredTheIndex() {
        val doc = OrderedEdits<String>(); val indexed = mutableSetOf<Long>()
        doc.onContentChange = { added, removed -> removed.forEach { indexed.remove(it.id) }; added.forEach { indexed.add(it.id) } }
        val stroke = doc.reserveStroke(); val erase = doc.beginErase()
        doc.erase(erase, candidates = { indexed }) { true }; doc.endErase(erase)
        doc.resolveStroke(stroke, "late")
        assertTrue(doc.entries.isEmpty())
        doc.undo()
        assertEquals(listOf("late"), doc.entries.toList())
    }
}
