package jp.handwriting.note.editor

import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.neomenia.misqnotes.drawing.WorldPoint
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotebookFlowTest {
    @Test fun cutSurvivesRecreatingEditorAndPastesEditableInkIntoAnotherNote() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(cache, "clipboard-${UUID.randomUUID()}")
        val sourceStore = ViewModelStore()
        val destinationStore = ViewModelStore()
        suspend fun start(store: ViewModelStore) = withContext(Dispatchers.Main) {
            ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also { it.start(root) }
        }
        suspend fun EditorViewModel.ready(predicate: (WorkspaceUi) -> Boolean) = withTimeout(15000) {
            workspace.first { !it.working && !it.saving && predicate(it) }
        }
        try {
            val source = start(sourceStore)
            source.ready { it.current == null }
            withContext(Dispatchers.Main) { source.createNote("Source") }
            val sourceId = source.ready { it.current != null }.current!!.id
            val inkColor = 0xFF205EB8.toInt()
            val original = withContext(Dispatchers.Main) {
                source.viewport.size(1000f, 1000f)
                val inputs = MutableStrokeInputBatch().add(InputToolType.STYLUS, 100f, 200f, 0, pressure = 0.5f)
                    .add(InputToolType.STYLUS, 200f, 250f, 20, pressure = 0.7f)
                val stroke = EditorStroke(Stroke(Brush.createWithColorIntArgb(StockBrushes.pressurePen(), inkColor, 3f, 0.1f), inputs))
                source.edits.resolveStroke(source.edits.reserveStroke(), stroke)
                source.selectLasso(listOf(WorldPoint(60f, 160f), WorldPoint(240f, 160f),
                    WorldPoint(240f, 290f), WorldPoint(60f, 290f)))
                stroke
            }
            withTimeout(15000) { source.ui.first { !it.busy && it.selectionCount == 1 } }
            withContext(Dispatchers.Main) { source.cutSelection() }
            withTimeout(15000) { source.ui.first { !it.busy && it.strokes == 0 } }
            assertTrue(source.clipboardAvailable.value)
            withContext(Dispatchers.Main) { source.closeNote() }
            val closed = source.ready { it.current == null }
            assertEquals(0, closed.notes.single { it.id == sourceId }.strokes)
            withContext(Dispatchers.Main) { sourceStore.clear() }

            val destination = start(destinationStore)
            destination.ready { it.current == null }
            assertTrue(destination.clipboardAvailable.value)
            withContext(Dispatchers.Main) { destination.createNote("Destination") }
            destination.ready { it.current != null }
            withContext(Dispatchers.Main) {
                destination.viewport.size(1000f, 1000f)
                destination.pasteAtViewportCenter()
            }
            withTimeout(15000) { destination.ui.first { !it.busy && it.selectionCount == 1 } }
            withContext(Dispatchers.Main) {
                val pasted = destination.selectedStrokes().single()
                assertNotEquals(original.storageId, pasted.storageId)
                assertEquals(inkColor, pasted.ink.brush.colorIntArgb)
                assertEquals(original.ink.inputs[1].pressure, pasted.ink.inputs[1].pressure, 0.01f)
                assertEquals(100f, pasted.ink.inputs[1].x - pasted.ink.inputs[0].x, 0.1f)
                destination.edits.undo()
                assertTrue(destination.edits.entries.isEmpty())
            }
        } finally {
            withContext(Dispatchers.Main) { sourceStore.clear(); destinationStore.clear() }
            root.deleteRecursively()
        }
    }

    @Test fun navigationDoesNotSaveButNextEditRecordsViewport() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "navigation-${UUID.randomUUID()}")
        val store = ViewModelStore()
        try {
            val model = withContext(Dispatchers.Main) {
                ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also { it.start(root) }
            }
            suspend fun ready(predicate: (WorkspaceUi) -> Boolean) = withTimeout(15000) {
                model.workspace.first { !it.working && !it.saving && predicate(it) }
            }
            ready { it.current == null }
            withContext(Dispatchers.Main) { model.createNote("Navigation") }
            val original = ready { it.current != null }.current!!
            withContext(Dispatchers.Main) { model.closeNote() }
            ready { it.current == null }
            val file = File(root, "notes/${original.id}.misq")
            val before = file.readBytes()
            withContext(Dispatchers.Main) { model.openNote(original.id) }
            ready { it.current != null }
            withContext(Dispatchers.Main) {
                model.viewport.size(1000f, 1000f)
                model.transformViewport(500f, 400f, 500f, 100f, 2f)
                model.viewportChanged()
                model.fitWidth()
                model.moveViewportFromPreview(0f, 5000f)
                model.viewportChanged()
                // A forced metadata save must also ignore changes in position alone.
                model.style()
                assertEquals(original, model.workspace.value.current)
                assertFalse(model.workspace.value.saving)
            }
            delay(800) // Let any mistakenly queued autosave finish.
            assertArrayEquals(before, file.readBytes())
            withContext(Dispatchers.Main) { model.closeNote() }
            ready { it.current == null }
            assertArrayEquals(before, file.readBytes())

            withContext(Dispatchers.Main) { model.openNote(original.id) }
            ready { it.current != null }
            assertEquals(ViewPosition(top = 5000f), model.viewport.position)
            val position = ViewPosition(top = 3000f, zoom = 2f)
            withContext(Dispatchers.Main) {
                model.viewport.restore(position)
                model.viewportChanged()
                val inputs = MutableStrokeInputBatch().add(InputToolType.STYLUS, 100f, 3200f, 0, pressure = 0.5f)
                    .add(InputToolType.STYLUS, 200f, 3300f, 20, pressure = 0.7f)
                val stroke = EditorStroke(Stroke(Brush.createWithColorIntArgb(StockBrushes.pressurePen(), 0xFF205EB8.toInt(), 3f, 0.1f), inputs))
                val id = model.edits.reserveStroke(); model.edits.resolveStroke(id, stroke)
            }
            ready { it.current?.position == position }
            withContext(Dispatchers.Main) { model.closeNote() }
            ready { it.current == null }
            val saved = jp.handwriting.note.storage.NoteFiles.open(File(root, "notes")).read(original.id).manifest
            assertEquals(position, saved.info.position)
            assertEquals(1, saved.strokes.size)
            assertTrue(saved.info.updatedAt > original.updatedAt)
        } finally {
            withContext(Dispatchers.Main) { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test fun autosaveCloseReopenAndNotebookIsolation() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "workspace-${UUID.randomUUID()}")
        val store = ViewModelStore()
        try {
            val model = withContext(Dispatchers.Main) {
                ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also { it.start(root) }
            }
            suspend fun ready(predicate: (WorkspaceUi) -> Boolean) = withTimeout(15000) { model.workspace.first { !it.working && predicate(it) } }
            ready { it.current == null }
            withContext(Dispatchers.Main) { model.createNote("A") }
            val first = ready { it.current != null }.current!!.id
            withContext(Dispatchers.Main) {
                val inputs = MutableStrokeInputBatch().add(InputToolType.STYLUS, 100f, 200f, 0, pressure = 0.5f)
                    .add(InputToolType.STYLUS, 200f, 300f, 20, pressure = 0.7f)
                val stroke = EditorStroke(Stroke(Brush.createWithColorIntArgb(StockBrushes.pressurePen(), 0xFF205EB8.toInt(), 3f, 0.1f), inputs))
                val id = model.edits.reserveStroke(); model.edits.resolveStroke(id, stroke)
                model.closeNote()
                model.viewportChanged() // Simulate an additional lifecycle callback while closing.
            }
            assertEquals(1, ready { it.current == null }.notes.single().strokes)
            withContext(Dispatchers.Main) { model.createNote("B") }
            ready { it.current != null }
            assertEquals(0, withContext(Dispatchers.Main) { model.edits.entries.size })
            withContext(Dispatchers.Main) { model.closeNote() }
            ready { it.current == null }
            withContext(Dispatchers.Main) { model.openNote(first) }
            ready { it.current?.id == first }
            assertEquals(1, withContext(Dispatchers.Main) { model.edits.entries.size })
            assertFalse(withContext(Dispatchers.Main) { model.edits.canUndo })
            assertFalse(model.workspace.value.saveFailed)
        } finally {
            withContext(Dispatchers.Main) { store.clear() }
            root.deleteRecursively()
        }
    }
}
