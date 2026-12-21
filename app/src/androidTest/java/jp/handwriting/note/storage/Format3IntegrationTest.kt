package jp.handwriting.note.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import jp.handwriting.note.AppMessages
import jp.handwriting.note.editor.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class Format3IntegrationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val provider = Uri.parse("content://net.neomenia.misqnotes.probe.tests.working-set")
    private fun provider(method: String, extras: Bundle? = null) = context.contentResolver.call(provider, method, null, extras)
    private fun stroke(id: Long, y: Float): OrderedEdits.Entry<EditorStroke> {
        val brush = androidx.ink.brush.Brush.createWithColorIntArgb(androidx.ink.brush.StockBrushes.marker(), 0xff202b33.toInt(), 3f, .1f)
        val inputs = androidx.ink.strokes.MutableStrokeInputBatch()
            .add(androidx.ink.brush.InputToolType.STYLUS, 100f, y, 0, pressure = .5f)
            .add(androidx.ink.brush.InputToolType.STYLUS, 120f, y + 20, 20, pressure = .5f)
        return OrderedEdits.Entry(id, EditorStroke(androidx.ink.strokes.Stroke(brush, inputs)))
    }

    @Test fun openingMultiplePacksRejectsCorruptionBeforePublishingAnyStrokes() = runBlocking {
        fixture { _, storage, _, _ ->
            val files = storage.noteFiles()
            val store = files.format3.store
            val note = files.create("Incrementally saved dense note")
            val repository = NoteRepository(files)
            val brush = androidx.ink.brush.Brush.createWithColorIntArgb(androidx.ink.brush.StockBrushes.marker(),
                0xff202b33.toInt(), 3f, .01f)
            fun dense(id: Long, y: Float): OrderedEdits.Entry<EditorStroke> {
                val inputs = androidx.ink.strokes.MutableStrokeInputBatch()
                repeat(3200) { i ->
                    inputs.add(androidx.ink.brush.InputToolType.STYLUS, 100f + i * .02f,
                        y + kotlin.math.sin(i * .2f) * 12, i * 8L, pressure = .3f + i % 31 * .01f)
                }
                return OrderedEdits.Entry(id, EditorStroke(androidx.ink.strokes.Stroke(brush, inputs)))
            }
            val groups = listOf(listOf(dense(1, 90f), dense(3, 90f)), listOf(dense(2, 90f), dense(4, 90f)),
                listOf(dense(5, 90f), dense(6, 90f), stroke(7, 500f)))
            for (group in groups) {
                val refs = group.map { StrokeRef(it.id, it.value.storageId) }
                repository.save(NoteSnapshot(note.copy(strokes = refs, nextId = 8L), group, loadedIds = refs.map { it.id }.toSet()))
            }
            val noteId = note.info.id
            val root = checkNotNull(store.current(noteId))
            val rows = store.find(root, (1L..7L).toSet())
            val visible = (1L..6L).map { rows.getValue(it) }
            assertTrue(visible.all { it.body.size >= 2048 })
            assertEquals(3, visible.map { it.body.objectId }.toSet().size)
            assertEquals(rows.getValue(6).body.objectId, rows.getValue(7).body.objectId)
            val pack = File(store.directory, "objects/${rows.getValue(7).body.objectId}")
            val position = ViewPosition(zoom = 6f)
            java.io.RandomAccessFile(pack, "rw").use { damaged ->
                val offset = damaged.length() - 1
                damaged.seek(offset)
                val original = damaged.readUnsignedByte()
                try {
                    damaged.seek(offset)
                    damaged.write(original xor 1)
                    val failure = runCatching { repository.loadVisible(noteId, 1f, position) }.exceptionOrNull()
                    assertEquals("Damaged body pack", failure?.message)
                    assertFalse(repository.regionPending(noteId, 0f, 1000f, emptySet()))
                    assertFalse(repository.retainsDecodedStrokes(noteId, emptySet()))
                } finally {
                    damaged.seek(offset)
                    damaged.write(original)
                }
            }
            val reopened = repository.loadVisible(noteId, 1f, position)
            assertTrue(reopened.partial)
            assertEquals(visible.map { it.ref }, reopened.entries.map { StrokeRef(it.id, it.value.storageId) })
            assertEquals(visible.map { it.body.hash }, reopened.entries.map { it.value.verifiedBodyHash })
        }
    }
    private suspend fun fixture(external: Boolean = false, secondStrokeY: Float = 10000f,
        test: suspend (File, NotebookStorage, NoteManifest, List<OrderedEdits.Entry<EditorStroke>>) -> Unit) {
        check(context.packageName == "net.neomenia.misqnotes.probe"); AppMessages.configure(context)
        val preferences = context.getSharedPreferences("note-storage", Context.MODE_PRIVATE)
        val saved = preferences.all.toMap(); preferences.edit().clear().commit()
        val folder = File(context.cacheDir, "format3-test-${UUID.randomUUID()}").also { it.mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var tree: Uri? = null
        try {
            val storage = NotebookStorage(context, folder, scope); assertFalse(storage.initialize())
            val files = storage.noteFiles(); val empty = files.create("three regions")
            val entries = listOf(stroke(1, 100f), stroke(2, secondStrokeY), stroke(3, 20000f))
            val manifest = empty.copy(strokes = entries.map { StrokeRef(it.id, it.value.storageId) }, nextId = 4)
            NoteRepository(files).save(NoteSnapshot(manifest, entries))
            val exchange = File(folder, "exchange-source/${manifest.info.id}.misq").also { it.parentFile!!.mkdirs() }
            files.format3.export(manifest.info.id, exchange)
            if (external) {
                @Suppress("DEPRECATION")
                val selected = provider("test-new-tree")!!.getParcelable<Uri>("tree")!!
                tree = selected
                context.contentResolver.takePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                storage.change(selected); assertTrue(storage.awaitSync())
            }
            test(folder, storage, manifest, entries)
        } finally {
            provider("test-hold-reads", Bundle().apply { putBoolean("hold", false) })
            provider("test-hold-writes", Bundle().apply { putBoolean("hold", false) })
            provider("test-fail-reads", Bundle().apply { putBoolean("fail", false) })
            provider("test-fail-writes", Bundle().apply { putBoolean("fail", false) })
            scope.coroutineContext[Job]!!.cancelAndJoin()
            tree?.let { selected ->
                DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(selected, DocumentsContract.getTreeDocumentId(selected)))
                runCatching { context.contentResolver.releasePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            }
            val edit = preferences.edit().clear()
            saved.forEach { (key, value) -> when (value) {
                is String -> edit.putString(key, value); is Boolean -> edit.putBoolean(key, value); is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value); is Float -> edit.putFloat(key, value)
                is Set<*> -> { @Suppress("UNCHECKED_CAST") val strings = value as Set<String>; edit.putStringSet(key, strings) }
            } }
            edit.commit(); folder.deleteRecursively()
        }
    }
    @Test fun openingLoadsVisibleInkAndDefersNearbyInkUntilContactEnds() = runBlocking {
        fixture(secondStrokeY = 350f) { folder, _, manifest, _ ->
            val restorePosition = ViewPosition(zoom = 4f, left = 50f, top = 50f)
            NoteViewPositions(File(folder, "view-positions")).write(manifest.info.id, restorePosition)
            val models = ViewModelStore()
            val model = withContext(Dispatchers.Main) {
                ViewModelProvider(models, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also {
                    it.viewport.size(1000f, 1000f)
                    it.configureStorage(context, folder)
                    it.start(folder)
                }
            }
            try {
                withTimeout(10000) { model.workspace.first { !it.working } }
                withContext(Dispatchers.Main) {
                    model.openNote(manifest.info.id)
                    model.prefetchIdle.contact(true)
                }
                withTimeout(10000) { model.workspace.first { it.current != null && !it.working } }
                delay(1200)
                withContext(Dispatchers.Main) {
                    assertEquals(restorePosition, model.viewport.position)
                    assertEquals(listOf(1L), model.edits.snapshot().map { it.id })
                    assertFalse(model.ui.value.busy)
                    model.prefetchIdle.contact(false)
                }
                delay(200)
                withContext(Dispatchers.Main) { assertEquals(listOf(1L), model.edits.snapshot().map { it.id }) }
                withTimeout(10000) { model.ui.first { !it.loadingRest } }
                withContext(Dispatchers.Main) { assertEquals(listOf(1L, 2L), model.edits.snapshot().map { it.id }) }
            } finally {
                val job = model.viewModelScope.coroutineContext[Job]!!
                withContext(Dispatchers.Main) { models.clear() }
                job.join()
            }
        }
    }
    @Test fun reopeningReusesDecodedInkOnlyForTheVerifiedContentAndViewport() = runBlocking {
        fixture(secondStrokeY = 350f) { _, storage, manifest, strokes ->
            val files = storage.noteFiles()
            val repository = NoteRepository(files)
            val id = manifest.info.id
            val position = ViewPosition(zoom = 4f, left = 50f, top = 50f)
            val first = repository.loadVisible(id, 1f, position)
            val repeated = repository.loadVisible(id, 1f, position)
            assertEquals(listOf(1L), repeated.entries.map { it.id })
            assertSame(first.entries.single().value, repeated.entries.single().value)
            assertTrue(repository.retainsDecodedStrokes(id, setOf(first.entries.single().value.ink)))

            val shifted = position.copy(left = 60f)
            val moved = repository.loadVisible(id, 1f, shifted)
            assertSame(repeated.entries.single().value, moved.entries.single().value)
            assertEquals(repeated.immutableRevisionId, moved.immutableRevisionId)

            val expanded = repository.loadVisible(id, 2f, shifted)
            assertEquals(listOf(1L, 2L), expanded.entries.map { it.id })
            assertSame(moved.entries.single().value, expanded.entries.first().value)
            val lower = repository.loadVisible(id, 1f, shifted.copy(top = 320f))
            assertEquals(listOf(2L), lower.entries.map { it.id })
            assertSame(expanded.entries.last().value, lower.entries.single().value)
            assertFalse(repository.retainsDecodedStrokes(id, setOf(first.entries.single().value.ink)))

            val returned = repository.loadVisible(id, 1f, shifted)
            assertNotSame(moved.entries.single().value, returned.entries.single().value)
            repository.rename(id, "changed revision")
            val renamed = repository.loadVisible(id, 1f, shifted)
            assertSame(returned.entries.single().value, renamed.entries.single().value)
            assertNotEquals(returned.immutableRevisionId, renamed.immutableRevisionId)
            assertEquals("changed revision", renamed.manifest.info.title)

            val store = files.format3.store
            store.installEdit { store.saveThumbnail(checkNotNull(store.current(id)), byteArrayOf(1)) }
            val previewed = repository.loadVisible(id, 1f, shifted)
            assertSame(renamed.entries.single().value, previewed.entries.single().value)
            assertNotEquals(renamed.immutableRevisionId, previewed.immutableRevisionId)

            val changed = OrderedEdits.Entry(1L, strokes.first().value.translated(1f, 0f))
            val ref = StrokeRef(changed.id, changed.value.storageId)
            repository.save(NoteSnapshot(NoteManifest(previewed.manifest.info, listOf(ref), manifest.nextId),
                listOf(changed), loadedIds = setOf(changed.id)))
            val edited = repository.loadVisible(id, 1f, shifted)
            assertNotSame(previewed.entries.single().value, edited.entries.single().value)
            assertEquals(ref, edited.entries.single().let { StrokeRef(it.id, it.value.storageId) })

            val root = checkNotNull(store.current(id))
            val pack = store.find(root, setOf(1L)).getValue(1L).body.objectId
            java.io.RandomAccessFile(File(store.directory, "objects/$pack"), "rw").use { file ->
                val lastByte = file.length() - 1
                file.seek(lastByte)
                val changed = file.readUnsignedByte() xor 1
                file.seek(lastByte)
                file.write(changed)
            }
            val failure = runCatching { repository.loadVisible(id, 2f, shifted) }.exceptionOrNull()
            assertTrue("Corrupt pack must fail even with cached ink", failure is IllegalArgumentException)
        }
    }
    @Test fun reopeningChecksBodyContentEvenWhenTheStorageIdMatches() = runBlocking {
        fixture(secondStrokeY = 350f) { folder, storage, manifest, strokes ->
            val files = storage.noteFiles()
            val repository = NoteRepository(files)
            val first = repository.loadVisible(manifest.info.id, 1f)
            assertEquals(listOf(1L, 2L), first.entries.map { it.id })

            val remote = ImmutableNoteStore(File(folder, "repacked-peer"))
            val base = remote.create(manifest.info)
            val original = strokes[1].value
            val newColor = 0xFFDE3100.toInt()
            val replacement = EditorStroke(original.ink.copy(original.ink.brush.copyWithColorIntArgb(newColor)),
                original.storageId)
            val repacked = remote.edit(base, manifest.info, manifest.nextId, emptySet(),
                strokes.map { entry ->
                    val stroke = if (entry.id == 2L) replacement else entry.value
                    StrokeRef(entry.id, stroke.storageId) to (stroke.placement to NoteRepository.encodeStroke(stroke))
                })
            val local = files.format3.store
            val previous = checkNotNull(local.current(manifest.info.id))
            assertNotEquals(local.find(previous, setOf(1L)).getValue(1).body.objectId,
                remote.find(repacked, setOf(1L)).getValue(1).body.objectId)
            remote.closure(repacked).forEach { objectId ->
                remote.openObject(objectId).use { local.importObject(objectId, it) }
            }
            local.install(repacked)

            val reopened = repository.loadVisible(manifest.info.id, 1f)
            assertNotEquals(first.immutableRevisionId, reopened.immutableRevisionId)
            fun visibleId(note: LoadedNote) = checkNotNull(jp.handwriting.note.editor.StrokeTileCache.visibleContentId(
                note.entries.map { it.id to it.value }))
            assertNotEquals(visibleId(first), visibleId(reopened))
            assertSame(first.entries[0].value, reopened.entries[0].value)
            assertEquals(first.entries[1].value.storageId, reopened.entries[1].value.storageId)
            assertNotSame(first.entries[1].value, reopened.entries[1].value)
            assertEquals(newColor, reopened.entries[1].value.ink.brush.colorIntArgb)
        }
    }

    @Test fun switchingNotesRetainsOnlyTheMostRecentDecodedViewports() = runBlocking {
        fixture { _, storage, manifest, _ ->
            val files = storage.noteFiles()
            val repository = NoteRepository(files)
            val original = repository.loadVisible(manifest.info.id, 1f).entries.single()
            val otherIds = List(4) { index ->
                val other = files.create("Other note $index")
                val entry = stroke(1, 100f)
                val ref = StrokeRef(entry.id, entry.value.storageId)
                repository.save(NoteSnapshot(other.copy(strokes = listOf(ref), nextId = 2L), listOf(entry)))
                other.info.id
            }
            val oldest = repository.loadVisible(otherIds.first(), 1f).entries.single()
            assertSame(original.value, repository.loadVisible(manifest.info.id, 1f).entries.single().value)
            otherIds.drop(1).forEach { repository.loadVisible(it, 1f) }
            assertTrue(repository.retainsDecodedStrokes(manifest.info.id, setOf(original.value.ink)))
            assertFalse(repository.retainsDecodedStrokes(otherIds.first(), setOf(oldest.value.ink)))
            assertSame(original.value, repository.loadVisible(manifest.info.id, 1f).entries.single().value)
            assertNotSame(oldest.value, repository.loadVisible(otherIds.first(), 1f).entries.single().value)
        }
    }

    @Test fun partialNoteSupportsContinuousSwipePinchAndLoadsFinalViewport() = runBlocking {
        fixture { folder, storage, manifest, _ ->
            val models = ViewModelStore()
            val model = withContext(Dispatchers.Main) {
                ViewModelProvider(models, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also {
                    it.viewport.size(1000f, 1000f); it.configureStorage(context, folder, File(folder, "ui-cache")); it.start(folder)
                }
            }
            suspend fun ready() = withTimeout(30000) {
                while (model.workspace.value.working || model.ui.value.busy || model.ui.value.loadingRest) delay(10)
            }
            try {
                ready()
                withContext(Dispatchers.Main) { model.openNote(manifest.info.id) }
                ready()
                withContext(Dispatchers.Main) {
                    assertTrue(model.ui.value.partialContent)
                    assertEquals(listOf(1L), model.edits.snapshot().map { it.id })
                    val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                        .getDisplay(android.view.Display.DEFAULT_DISPLAY)
                    val canvas = InkCanvasView(context.createDisplayContext(display), model)
                    canvas.layout(0, 0, 1000, 1000)
                    fun touch(action: Int, vararg points: Pair<Float, Float>) {
                        val properties = points.indices.map { index -> android.view.MotionEvent.PointerProperties().apply {
                            id = index; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
                        } }.toTypedArray()
                        val coordinates = points.map { point -> android.view.MotionEvent.PointerCoords().apply {
                            x = point.first; y = point.second; pressure = 1f
                        } }.toTypedArray()
                        val event = android.view.MotionEvent.obtain(0L, 10L, action, points.size, properties, coordinates,
                            0, 0, 1f, 1f, 1, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { assertTrue(canvas.onTouchEvent(event)) } finally { event.recycle() }
                    }
                    val down = android.view.MotionEvent.ACTION_DOWN
                    val move = android.view.MotionEvent.ACTION_MOVE
                    val up = android.view.MotionEvent.ACTION_UP
                    // Multiple samples in one UI turn reproduce cancellation before IO can finish.
                    touch(down, 500f to 900f)
                    touch(move, 500f to 500f)
                    assertFalse(model.ui.value.busy)
                    touch(move, 500f to 100f)
                    assertEquals(800f, model.viewport.position.top, .01f)
                    touch(up, 500f to 100f)
                    // No UI turn/IO completion between lifting the finger and
                    // changing tools or starting the next document operation.
                    assertFalse(model.ui.value.busy)
                    model.chooseTool(EditorTool.ERASER)
                    assertEquals(EditorTool.ERASER, model.ui.value.tool)
                    model.chooseTool(EditorTool.PEN)
                    assertEquals(EditorTool.PEN, model.ui.value.tool)
                    val operation = model.edits.reserveStroke()
                    model.edits.resolveStroke(operation, stroke(operation, 900f).value)
                    assertTrue(model.ui.value.canUndo)
                    model.edits.undo()
                    assertEquals(listOf(1L), model.edits.snapshot().map { it.id })
                }
                ready()
                val loadingInteraction = async(Dispatchers.Main.immediate) {
                    model.ui.first { it.loadingRegion }
                    assertFalse(model.ui.value.busy)
                    model.chooseTool(EditorTool.ERASER)
                    assertEquals(EditorTool.ERASER, model.ui.value.tool)
                    model.chooseTool(EditorTool.PEN)
                    assertEquals(EditorTool.PEN, model.ui.value.tool)
                    // Keep the Ink handoff pending while the old content arrives.
                    model.edits.reserveStroke()
                }
                withContext(Dispatchers.Main) {
                    val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                        .getDisplay(android.view.Display.DEFAULT_DISPLAY)
                    val canvas = InkCanvasView(context.createDisplayContext(display), model)
                    canvas.layout(0, 0, 1000, 1000)
                    fun touch(action: Int, vararg xs: Float, y: Float = 500f) {
                        val properties = xs.indices.map { i -> android.view.MotionEvent.PointerProperties().apply {
                            id = i; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
                        } }.toTypedArray()
                        val coordinates = xs.map { value -> android.view.MotionEvent.PointerCoords().apply {
                            x = value; this.y = y; pressure = 1f
                        } }.toTypedArray()
                        val event = android.view.MotionEvent.obtain(0L, 10L, action, xs.size, properties, coordinates,
                            0, 0, 1f, 1f, 1, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { canvas.onTouchEvent(event) } finally { event.recycle() }
                    }
                    touch(android.view.MotionEvent.ACTION_DOWN, 400f)
                    touch(android.view.MotionEvent.ACTION_POINTER_DOWN or (1 shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT), 400f, 600f)
                    touch(android.view.MotionEvent.ACTION_MOVE, 300f, 700f)
                    assertEquals(2f, model.viewport.position.zoom, .01f)
                    assertFalse(model.ui.value.busy)
                    touch(android.view.MotionEvent.ACTION_MOVE, 350f, 650f)
                    assertEquals(1.5f, model.viewport.position.zoom, .01f)
                    touch(android.view.MotionEvent.ACTION_POINTER_UP or (1 shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT), 350f, 650f)
                    touch(android.view.MotionEvent.ACTION_UP, 350f)
                    assertFalse(model.ui.value.busy)
                    model.chooseTool(EditorTool.HIGHLIGHTER)
                    assertEquals(EditorTool.HIGHLIGHTER, model.ui.value.tool)
                    model.chooseTool(EditorTool.PEN)
                    assertEquals(EditorTool.PEN, model.ui.value.tool)
                    touch(android.view.MotionEvent.ACTION_DOWN, 350f)
                    // Start another pan immediately, this time to an unread region.
                    touch(android.view.MotionEvent.ACTION_MOVE, 350f, y = -13000f)
                    touch(android.view.MotionEvent.ACTION_UP, 350f, y = -13000f)
                    assertFalse(model.viewportGestureActive)
                }
                val drawing = withTimeout(30000) { loadingInteraction.await() }
                withContext(Dispatchers.Main) {
                    assertTrue(model.ui.value.loadingRegion)
                    assertFalse(model.edits.snapshot().any { it.id == 2L })
                    model.edits.resolveStroke(drawing, stroke(drawing, 10100f).value)
                    assertTrue(model.ui.value.canUndo)
                }
                withTimeout(30000) {
                    while (model.edits.snapshot().none { it.id == 2L }) delay(10)
                }
                ready()
                assertTrue(model.edits.snapshot().any { it.id == 2L })
                assertFalse(model.edits.snapshot().any { it.id == 3L })
                assertNull(model.workspace.value.error)
                withContext(Dispatchers.Main) {
                    model.edits.undo()
                    assertTrue(model.edits.snapshot().any { it.id == 2L })
                    assertFalse(model.edits.snapshot().any { it.id == drawing })
                    model.fitWidth()
                    assertFalse(model.ui.value.busy)
                    model.chooseTool(EditorTool.ERASER)
                    assertEquals(EditorTool.ERASER, model.ui.value.tool)
                }
                withContext(Dispatchers.Main) { model.closeNote() }
                ready()
            } finally {
                val job = model.viewModelScope.coroutineContext[Job]!!
                withContext(Dispatchers.Main) { models.clear() }; job.join()
            }
        }
    }
    @Test fun editorSavesReopensAndExportsWithoutDailyMisqReconstruction() = runBlocking {
        fixture { folder, storage, manifest, _ ->
            val before = ContentHash.digest(File(folder, "exchange-source/${manifest.info.id}.misq"))
            val models = ViewModelStore(); val model = withContext(Dispatchers.Main) {
                ViewModelProvider(models, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also {
                    it.viewport.size(1000f, 1000f); it.configureStorage(context, folder, File(folder, "ui-cache")); it.start(folder)
                }
            }
            suspend fun waitFor(check: () -> Boolean) { withTimeout(30000) { while (!check()) delay(10) } }
            try {
                waitFor { !model.workspace.value.working }
                waitFor { !model.workspace.value.working && model.storageLocation.value.format3 }
                assertEquals(before, ContentHash.digest(File(folder, "exchange-source/${manifest.info.id}.misq")))
                withContext(Dispatchers.Main) { model.openNote(manifest.info.id) }
                waitFor { model.workspace.value.current?.id == manifest.info.id && !model.ui.value.busy && !model.workspace.value.working && !model.ui.value.loadingRest }
                assertEquals(listOf(1L), model.edits.snapshot().map { it.id })
                withContext(Dispatchers.Main) { model.edits.addAll(listOf(stroke(99, 150f).value)) }
                waitFor { !model.workspace.value.saving }
                assertEquals("Autosave keeps the persisted edit available to undo", listOf(1L, 4L), model.edits.snapshot().map { it.id })
                assertTrue("Autosave must retain undo history", model.edits.canUndo)
                withContext(Dispatchers.Main) { model.edits.undo() }
                waitFor { !model.workspace.value.saving }
                assertEquals(listOf(1L), model.edits.snapshot().map { it.id })
                assertTrue("Autosaved undo must retain redo history", model.edits.canRedo)
                withContext(Dispatchers.Main) { model.edits.redo() }
                waitFor { !model.workspace.value.saving }
                assertEquals(listOf(1L, 4L), model.edits.snapshot().map { it.id })
                assertTrue("Autosaved redo must retain undo history", model.edits.canUndo)
                withContext(Dispatchers.Main) { model.closeNote() }
                waitFor { model.workspace.value.current == null && !model.workspace.value.working }
                assertFalse("Closing a note clears undo history", model.edits.canUndo)
                assertFalse("Closing a note clears redo history", model.edits.canRedo)
                assertFalse(File(folder, "format3-working/notes/${manifest.info.id}.misq").exists())
                withContext(Dispatchers.Main) { model.openNote(manifest.info.id) }
                waitFor { model.workspace.value.current != null && !model.ui.value.busy && !model.workspace.value.working }
                assertEquals(listOf(1L, 4L), model.edits.snapshot().map { it.id })
                assertFalse("Reopening saved ink does not restore undo history", model.edits.canUndo)
                assertFalse("Reopening saved ink does not restore redo history", model.edits.canRedo)
                assertEquals(4, model.ui.value.strokes)
                val exported = withContext(Dispatchers.Main) { model.exportSnapshot(manifest.info.id) }
                assertEquals(listOf(1L, 2L, 3L, 4L), exported.entries.map { it.id })
                val standalone = File(folder, "standalone.tmp")
                withContext(Dispatchers.Main) { model.exportNotebookFile(manifest.info.id, standalone) }
                MisqFile(standalone).validate()
                assertEquals(listOf(1L, 2L, 3L, 4L), MisqFile(standalone).index().manifest.strokes.map { it.id })
                withContext(Dispatchers.Main) { model.closeNote() }
                waitFor { model.workspace.value.current == null && !model.workspace.value.working }
                val fromList = withContext(Dispatchers.Main) { model.exportSnapshot(manifest.info.id) }
                assertEquals(exported.manifest.strokes, fromList.manifest.strokes.sortedBy { it.id })
                assertEquals(exported.entries.map { it.value.storageId }, fromList.entries.map { it.value.storageId })
            } finally { val job = model.viewModelScope.coroutineContext[Job]!!; withContext(Dispatchers.Main) { models.clear() }; job.join() }
            assertTrue(storage.usesImmutable)
        }
    }
    @Test fun externalImportedNoteRetainsOriginalAndRoundTripsPartialEditsAcrossRestart() = runBlocking {
        fixture(external = true) { folder, storage, manifest, entries ->
            assertTrue(storage.usesImmutable); assertTrue(withTimeout(30000) { storage.awaitSync() })
            val old = File(folder, "exchange-source/${manifest.info.id}.misq"); val expected = ContentHash.digest(old)
            val repository = NoteRepository(storage.noteFiles(), persist = { storage.write(it) })
            val visible = repository.loadVisible(manifest.info.id, 1f); assertTrue(visible.partial); assertEquals(listOf(1L), visible.entries.map { it.id })
            val moved = OrderedEdits.Entry(1L, entries[0].value.translated(0f, 6000f))
            val next = NoteManifest(manifest.info.copy(title = "edited in packs"), listOf(StrokeRef(1, moved.value.storageId)), 4)
            provider("test-fail-reads", Bundle().apply { putBoolean("fail", true) })
            repository.save(NoteSnapshot(next, listOf(moved), loadedIds = setOf(1), addedSince = 4))
            assertFalse(File(folder, "format3-working/notes/${manifest.info.id}.misq").exists())
            provider("test-fail-reads", Bundle().apply { putBoolean("fail", false) })
            assertTrue(withTimeout(30000) { storage.awaitSync() })
            val restartedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
            val restarted = NotebookStorage(context, folder, restartedScope)
            assertTrue(restarted.initialize()); restarted.initializeRemote()
            val loaded = NoteRepository(restarted.noteFiles()).load(manifest.info.id)
            assertEquals("edited in packs", loaded.manifest.info.title)
            assertEquals(listOf(moved.value.storageId, entries[1].value.storageId, entries[2].value.storageId), loaded.entries.map { it.value.storageId })
            assertEquals(expected, ContentHash.digest(old))
            val exported = restarted.noteFiles().document(manifest.info.id)
            exported.validate(); assertEquals(3, exported.index().manifest.strokes.size)
            assertTrue(exported.index().events.size > manifest.strokes.size)
            } finally { restartedScope.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }
    @Test fun externalEditDraftStaysLocalAcrossSettingsRetriesAndPublishesOneSquashedRootOnClose() = runBlocking {
        fixture(external = true) { folder, storage, manifest, entries ->
            assertTrue(storage.awaitSync())
            val id = manifest.info.id
            val files = storage.noteFiles()
            val library = files.format3!!
            val store = library.store
            val opening = checkNotNull(store.current(id))
            val observer = IndexedExternalTransport(ImmutableNoteStore(File(folder, "remote-observer")),
                PackedDocumentDirectory(context.contentResolver, checkNotNull(storage.uri), IndexedExternalTransport.DIRECTORY_NAME))
            val repository = NoteRepository(files)
            fun edit(y: Float, title: String) {
                val changed = OrderedEdits.Entry(1L, entries[0].value.translated(0f, y))
                val refs = manifest.strokes.map { ref -> if (ref.id == changed.id) StrokeRef(ref.id, changed.value.storageId) else ref }
                val snapshot = NoteSnapshot(NoteManifest(manifest.info.copy(title = title), refs, manifest.nextId),
                    listOf(changed), loadedIds = setOf(changed.id))
                storage.writeDraft(id) { repository.save(snapshot) }
            }

            edit(100f, "first durable draft")
            val firstDraft = checkNotNull(store.current(id))
            assertNotEquals(opening.id, firstDraft.id)
            assertTrue(storage.hasDraft(id))
            assertEquals(listOf(opening.id), observer.heads(id).map { it.id })

            // Publishing notebook settings must not expose the active note draft.
            storage.write {
                val prefs = LibraryPreferencesFile(File(folder, "library.hwp"))
                prefs.write(prefs.read().added("draft-safe settings", null))
            }
            assertTrue(storage.awaitSync())
            assertEquals(listOf(opening.id), observer.heads(id).map { it.id })

            // A failed settings write and its retry still leave the active note at its opening root.
            provider("test-fail-writes", Bundle().apply { putBoolean("fail", true) })
            storage.write {
                val prefs = LibraryPreferencesFile(File(folder, "library.hwp"))
                prefs.write(prefs.read().added("retry settings", null))
            }
            assertFalse(storage.awaitSync())
            assertEquals(listOf(opening.id), observer.heads(id).map { it.id })
            provider("test-fail-writes", Bundle().apply { putBoolean("fail", false) })
            storage.retryPending()
            assertTrue(storage.awaitSync())
            assertEquals(listOf(opening.id), observer.heads(id).map { it.id })

            edit(250f, "final editor save")
            val finalDraft = checkNotNull(store.current(id))
            assertNotEquals(firstDraft.id, finalDraft.id)
            assertEquals("final editor save", library.manifest(id).info.title)
            assertEquals(listOf(opening.id), observer.heads(id).map { it.id })

            provider("test-hold-writes", Bundle().apply { putBoolean("hold", true) })
            storage.finishEditSession()
            assertFalse(storage.hasDraft(id))
            val finalRoot = checkNotNull(store.current(id))
            assertNotEquals(finalDraft.id, finalRoot.id)
            assertEquals(listOf(opening.id), finalRoot.parents)
            assertFalse(store.closure(finalRoot).contains(finalDraft.id))
            assertEquals("final editor save", NoteRepository(files).load(id).manifest.info.title)

            // Reopen before the provider accepts the first close. Only its sealed root may be sent.
            val reopened = repository.load(id)
            assertEquals("final editor save", reopened.manifest.info.title)
            edit(400f, "next edit")
            val nextDraft = checkNotNull(store.current(id))
            assertNotEquals(finalRoot.id, nextDraft.id)
            provider("test-hold-writes", Bundle().apply { putBoolean("hold", false) })
            assertTrue(storage.awaitSync())
            assertEquals(listOf(finalRoot.id), observer.heads(id).map { it.id })
            storage.finishEditSession()
            assertTrue(storage.awaitSync())
            val nextRoot = checkNotNull(store.current(id))
            assertEquals(listOf(finalRoot.id), nextRoot.parents)
            assertFalse(store.closure(nextRoot).contains(nextDraft.id))
            assertEquals(listOf(nextRoot.id), observer.heads(id).map { it.id })
            assertEquals("next edit", NoteRepository(files).load(id).manifest.info.title)
        }
    }

    @Test fun externalEditorKeepsNewNoteUnadvertisedUntilClosePublishesInk() = runBlocking {
        fixture(external = true) { folder, storage, _, _ ->
            assertTrue(storage.awaitSync())
            val remoteRoot = PackedDocumentDirectory(context.contentResolver, checkNotNull(storage.uri), IndexedExternalTransport.DIRECTORY_NAME)
            val observer = IndexedExternalTransport(ImmutableNoteStore(File(folder, "remote-observer")), remoteRoot)
            val settingsBefore = observer.heads(Format3Library.SETTINGS_ID).single().id
            val models = ViewModelStore()
            val model = withContext(Dispatchers.Main) {
                ViewModelProvider(models, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also {
                    it.viewport.size(1000f, 1000f)
                    it.configureStorage(context, folder, File(folder, "editor-cache"))
                    it.start(folder)
                }
            }
            try {
                withTimeout(30000) { model.workspace.first { !it.working && !it.syncing } }
                withContext(Dispatchers.Main) { model.createNote("external draft") }
                val id = withTimeout(30000) { model.workspace.first { it.current != null && !it.working }.current!!.id }
                withContext(Dispatchers.Main) {
                    val strokeId = model.edits.reserveStroke()
                    model.edits.resolveStroke(strokeId, stroke(strokeId, 180f).value)
                }
                withTimeout(30000) {
                    model.workspace.first { it.current?.id == id && !it.working && !it.saving }
                    while (Format3Storage(folder).open().current(id)?.count != 1) delay(10)
                }
                val preview = File(folder, "format3-working/notes/$id/thumbnail-v2.png")
                withTimeout(30000) { while (!preview.isFile) delay(10) }
                assertTrue("Local autosave keeps the stroke", checkNotNull(Format3Storage(folder).open().current(id)).count > 0)
                assertTrue("Autosave prepares a local preview", preview.isFile)
                assertTrue("The new note stays hidden remotely while editing", observer.heads(id).isEmpty())

                // Force a real external publication while the editor still owns the new-note draft.
                withContext(Dispatchers.Main) { model.createFolder("published while editing", null) }
                withTimeout(30000) {
                    while (observer.heads(Format3Library.SETTINGS_ID).single().id == settingsBefore) delay(20)
                }
                assertTrue("Settings publication does not advertise the open note", observer.heads(id).isEmpty())

                withContext(Dispatchers.Main) { model.closeNote() }
                withTimeout(30000) { model.workspace.first { it.current == null && !it.working } }
                val published = withTimeout(30000) {
                    while (true) {
                        val heads = observer.heads(id)
                        if (heads.isNotEmpty()) return@withTimeout heads
                        delay(20)
                    }
                    emptyList()
                }
                assertEquals("Close publishes one advertised commit", 1, remoteRoot.directory("notes").directory(id).files().names().count { it.startsWith("commit-") })
                assertEquals("The advertised commit contains ink", 1, published.single().count)
            } finally {
                val job = model.viewModelScope.coroutineContext[Job]!!
                withContext(Dispatchers.Main) { models.clear() }
                job.join()
            }
        }
    }

    @Test fun interruptedExternalEditIsSealedFromItsLastDurableAutosaveOnStartup() = runBlocking {
        fixture(external = true) { folder, storage, manifest, entries ->
            assertTrue(storage.awaitSync())
            val id = manifest.info.id
            val files = storage.noteFiles()
            val opening = checkNotNull(files.format3!!.store.current(id))
            val observer = IndexedExternalTransport(ImmutableNoteStore(File(folder, "remote-observer")),
                PackedDocumentDirectory(context.contentResolver, checkNotNull(storage.uri), IndexedExternalTransport.DIRECTORY_NAME))
            val changed = OrderedEdits.Entry(1L, entries[0].value.translated(0f, 900f))
            val refs = manifest.strokes.map { ref -> if (ref.id == changed.id) StrokeRef(ref.id, changed.value.storageId) else ref }
            val repository = NoteRepository(files)
            storage.writeDraft(id) {
                repository.save(NoteSnapshot(NoteManifest(manifest.info.copy(title = "survived interruption"), refs, manifest.nextId),
                    listOf(changed), loadedIds = setOf(changed.id)))
            }
            val durableDraft = checkNotNull(files.format3!!.store.current(id))
            assertTrue(storage.hasDraft(id))
            assertEquals(listOf(opening.id), observer.heads(id).map { it.id })

            // A fresh storage object models process death; initialize seals without replaying edits.
            val restartedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val restarted = NotebookStorage(context, folder, restartedScope)
                assertTrue(restarted.initialize())
                assertFalse(restarted.hasDraft(id))
                val sealed = checkNotNull(restarted.noteFiles().format3!!.store.current(id))
                assertNotEquals(durableDraft.id, sealed.id)
                assertEquals(listOf(opening.id), sealed.parents)
                assertFalse(restarted.noteFiles().format3!!.store.closure(sealed).contains(durableDraft.id))
                assertEquals("survived interruption", restarted.noteFiles().format3!!.manifest(id).info.title)
                restarted.initializeRemote()
                assertTrue(restarted.awaitSync())
                assertEquals(listOf(sealed.id), observer.heads(id).map { it.id })
            } finally {
                restartedScope.coroutineContext[Job]!!.cancelAndJoin()
            }
        }
    }
    @Test fun concurrentLibrarySettingsAreRetainedAndCanBeExplicitlyResolved() = runBlocking {
        fixture(external = true) { folder, storage, _, _ ->
            assertTrue(storage.awaitSync())
            val library = storage.noteFiles().format3!!; val store = library.store
            val base = store.current(Format3Library.SETTINGS_ID)!!
            val other = ImmutableNoteStore(File(folder, "another-device"))
            Format3Storage(folder).backup(store, other)
            val json = org.json.JSONObject(String(store.thumbnail(base)!!, Charsets.UTF_8))
            val original = NotebookFolders.decode(LibraryJson.unwrap(java.util.Base64.getDecoder().decode(json.getString("folders.hwp"))))
            val remoteFolders = original.added("from other device", null)
            json.put("folders.hwp", java.util.Base64.getEncoder().encodeToString(LibraryJson.envelope(NotebookFolders.encode(remoteFolders))))
            val foreign = other.saveThumbnail(other.root(base.id), json.toString().toByteArray(Charsets.UTF_8))
            other.install(foreign, validate = false)
            val transport = IndexedExternalTransport(other, PackedDocumentDirectory(context.contentResolver, storage.uri!!, IndexedExternalTransport.DIRECTORY_NAME))
            transport.publish(foreign)
            storage.write {
                val preferences = LibraryPreferencesFile(File(folder, "library.hwp")); preferences.write(preferences.read().added("this device", null))
            }
            assertTrue(storage.awaitSync())
            storage.retryPending(); assertFalse(storage.awaitSync())
            assertEquals(2, storage.settingsVersions.size)
            storage.resolveSettingsVersion(foreign.id); assertTrue(storage.awaitSync())
            assertTrue(storage.settingsVersions.isEmpty())
            assertEquals(listOf("from other device"), LibraryPreferencesFile(File(folder, "library.hwp")).read().folders.map { it.name })
            assertEquals(1, transport.heads(Format3Library.SETTINGS_ID).size)
        }
    }
    @Test fun blockedPreviewDownloadDoesNotBlockDurableEditingOrPublishAnOlderPreview() = runBlocking {
        fixture(external = true) { folder, storage, manifest, entries ->
            assertTrue(storage.awaitSync())
            val files = storage.noteFiles(); val library = files.format3!!; val root = library.store.current(manifest.info.id)!!
            val firstPack = library.store.find(root, setOf(1)).getValue(1).body.objectId
            assertTrue(File(library.store.directory, "objects/$firstPack").delete())
            val repository = NoteRepository(files, persist = { storage.write(it) })
            provider("test-hold-reads", Bundle().apply { putBoolean("hold", true) })
            val preview = async(Dispatchers.IO) { repository.preview(manifest.info.id) }
            withTimeout(10000) { while (!provider("test-read-waiting")!!.getBoolean("waiting")) delay(10) }
            val changed = OrderedEdits.Entry(2L, entries[1].value.translated(0f, 1000f))
            withTimeout(2000) { withContext(Dispatchers.Default) {
                repository.save(NoteSnapshot(NoteManifest(manifest.info.copy(title = "saved while preview waits"), listOf(StrokeRef(2, changed.value.storageId)), 4), listOf(changed), loadedIds = setOf(2)))
            } }
            assertEquals("saved while preview waits", library.manifest(manifest.info.id).info.title)
            provider("test-hold-reads", Bundle().apply { putBoolean("hold", false) })
            preview.await(); assertTrue(storage.awaitSync())
            assertEquals(changed.value.storageId, library.manifest(manifest.info.id).strokes.first { it.id == 2L }.storageId)
            assertFalse(library.thumbnailCurrent(manifest.info.id))
        }
    }
    @Test fun previewDiscardsItsFileWhenTheHeadChangesBeforePublication() = runBlocking {
        fixture { _, storage, manifest, _ ->
            val files = storage.noteFiles()
            val id = manifest.info.id
            var replaceHead = true
            val repository = NoteRepository(files, persist = { publish ->
                storage.write {
                    if (replaceHead) {
                        replaceHead = false
                        files.rename(id, "Changed before publishing preview")
                    }
                    publish()
                }
            })
            val target = repository.preview(id)
            assertFalse(replaceHead)
            assertEquals("Changed before publishing preview", files.read(id).manifest.info.title)
            assertFalse(target.exists())
            assertFalse(files.thumbnailIsCurrent(id))
            assertTrue(repository.preview(id).exists())
            assertTrue(files.thumbnailIsCurrent(id))
        }
    }
    @Test fun divergentAppendIsResolvedThroughExistingConflictHandlingWithoutLosingEitherParent() = runBlocking {
        fixture(external = true) { folder, storage, manifest, _ ->
            assertTrue(storage.awaitSync())
            val files = storage.noteFiles(); val library = files.format3!!; val store = library.store
            val base = store.current(manifest.info.id)!!
            val other = ImmutableNoteStore(File(folder, "another-device")); Format3Storage(folder).backup(store, other)
            val appended = stroke(4, 300f)
            val foreign = other.edit(other.root(base.id), base.info, 5, emptySet(), listOf(
                StrokeRef(4, appended.value.storageId) to (appended.value.placement to NoteRepository.encodeStroke(appended.value))))
            other.install(foreign, validate = false)
            val transport = IndexedExternalTransport(other, PackedDocumentDirectory(context.contentResolver, storage.uri!!, IndexedExternalTransport.DIRECTORY_NAME))
            transport.publish(foreign)
            storage.write { store.install(store.edit(base, base.info.copy(color = 0xff445566.toInt()), base.nextId, emptySet(), emptyList()), validate = false) }
            assertTrue(storage.awaitSync()); storage.retryPending(); assertTrue(storage.awaitSync())
            val conflicts = NoteConflicts(files.directory, File(folder, "conflicts"), storage::contains, storage::ensure, includeHistory = true)
            val conflict = conflicts.scan().single()
            val repository = NoteRepository(files, persist = { storage.write(it) })
            assertNotNull(repository.autoMergeConflict(conflicts, conflict))
            assertEquals(listOf(1L, 2L, 3L, 4L), repository.load(manifest.info.id).entries.map { it.id })
            assertTrue(storage.awaitSync()); assertEquals(1, transport.heads(manifest.info.id).size)
            assertTrue(conflicts.scan().isEmpty())
        }
    }
    @Test fun cancelledViewportDownloadDoesNotHoldTheDurableSaveLock() = runBlocking {
        fixture(external = true) { folder, storage, manifest, entries ->
            assertTrue(storage.awaitSync())
            val files = storage.noteFiles(); val library = files.format3!!; val root = library.store.current(manifest.info.id)!!
            val missing = library.store.find(root, setOf(2)).getValue(2).body.objectId
            val body = File(library.store.directory, "objects/$missing"); assertTrue(body.delete())
            val repository = NoteRepository(files, persist = { storage.write(it) })
            repository.loadVisible(manifest.info.id, 1f)
            provider("test-hold-reads", Bundle().apply { putBoolean("hold", true) })
            val download = async(Dispatchers.IO) {
                val context = currentCoroutineContext()
                repository.loadNextRegion(manifest.info.id, 10000f, 11000f, setOf(1)) { context.ensureActive() }
            }
            withTimeout(10000) { while (!provider("test-read-waiting")!!.getBoolean("waiting")) delay(10) }
            download.cancel()
            val changed = OrderedEdits.Entry(1L, entries[0].value.translated(0f, 50f))
            withTimeout(2000) { withContext(Dispatchers.Default) {
                repository.save(NoteSnapshot(NoteManifest(manifest.info, listOf(StrokeRef(1, changed.value.storageId)), 4), listOf(changed), loadedIds = setOf(1)))
            } }
            provider("test-hold-reads", Bundle().apply { putBoolean("hold", false) })
            download.join(); assertTrue(storage.awaitSync())
            assertFalse(body.exists())
            assertEquals(changed.value.storageId, library.manifest(manifest.info.id).strokes.first { it.id == 1L }.storageId)
        }
    }
}
