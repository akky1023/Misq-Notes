package jp.handwriting.note.editor

import android.graphics.Color
import android.graphics.RectF
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import jp.handwriting.note.storage.NotePaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NotePreviewRastersTest {
    @Test fun rendersDistantInkWhileTheEditorKeepsItUnloaded(): Unit = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val directory = Files.createTempDirectory(cache.toPath(), "preview-unloaded-").toFile()
        val store = ViewModelStore()
        val model = withContext(Dispatchers.Main) {
            ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also { it.start(directory) }
        }
        try {
            withTimeout(15_000) { model.workspace.first { !it.working } }
            withContext(Dispatchers.Main) { model.createNote("Distant preview") }
            val note = withTimeout(15_000) { model.workspace.first { !it.working && it.current != null } }.current!!
            val distant = EditorStroke(
                Stroke(
                    Brush.createWithColorIntArgb(StockBrushes.marker(), Color.BLUE, 30f, 0.1f),
                    MutableStrokeInputBatch().add(InputToolType.STYLUS, 100f, 20_500f, 0, pressure = 1f)
                        .add(InputToolType.STYLUS, 900f, 20_500f, 100, pressure = 1f),
                ),
            )
            withContext(Dispatchers.Main) {
                model.edits.addAll(listOf(distant))
                model.closeNote()
            }
            withTimeout(15_000) { model.workspace.first { !it.working && it.current == null } }
            withContext(Dispatchers.Main) {
                model.prefetchIdle.contact(true)
                model.openNote(note.id)
            }
            withTimeout(15_000) { model.workspace.first { !it.working && it.current?.id == note.id } }
            val render = withContext(Dispatchers.Main) {
                assertTrue(model.ui.value.partialContent)
                assertTrue(model.edits.entries.isEmpty())
                assertNull(model.previewRasterSnapshotOrNull("different-note-id"))
                assertNotNull(model.previewRasterSnapshotOrNull(note.id))
                model.previewRasterSnapshot()
            }
            val bitmap = render(RectF(0f, 20_000f, Viewport.WIDTH, 21_000f))
            assertEquals(Color.BLUE, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
            withContext(Dispatchers.Main) {
                assertTrue(model.edits.entries.isEmpty())
                model.prefetchIdle.contact(false)
                model.closeNote()
            }
            withTimeout(15_000) { model.workspace.first { !it.working && it.current == null } }
            withContext(Dispatchers.Main) {
                assertNull(model.previewRasterSnapshotOrNull())
                assertNull(model.previewRasterSnapshotOrNull(note.id))
            }
        } finally {
            withContext(Dispatchers.Main) { store.clear() }
            directory.deleteRecursively()
        }
    }

    @Test fun openedNoteReusesCompressedBandAndEditsRenderFreshPixels() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val directory = Files.createTempDirectory(cache.toPath(), "preview-rasters-").toFile()
        try {
            val paper = NotePaper()
            val band = RectF(0f, 0f, Viewport.WIDTH, Viewport.WIDTH)
            val rasters = NotePreviewRasters(directory)
            var strokeReads = 0
            val first = rasters.render(1L, "opened-revision", paper, band) {
                strokeReads++
                emptyList()
            }
            assertEquals(192, first.width)
            assertEquals(192, first.height)
            val same = rasters.render(1L, "opened-revision", paper, band) { error("Expected memory cache") }
            assertSame(first, same)

            val files = directory.listFiles().orEmpty()
            assertEquals(1, files.size)
            assertEquals("webp", files.single().extension)
            assertTrue(files.single().length() in 1 until first.byteCount.toLong())
            val reopened = NotePreviewRasters(directory)
            val disk = reopened.render(10L, "opened-revision", paper, band) { error("Expected disk cache") }
            assertEquals(first.width, disk.width)
            assertEquals(first.height, disk.height)

            reopened.render(11L, null, paper, band) {
                strokeReads++
                emptyList()
            }
            assertEquals(2, strokeReads)
            assertEquals(files.toList(), directory.listFiles().orEmpty().toList())
        } finally {
            directory.deleteRecursively()
        }
    }
}
