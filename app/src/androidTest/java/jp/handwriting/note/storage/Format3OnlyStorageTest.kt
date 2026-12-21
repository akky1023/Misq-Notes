package jp.handwriting.note.storage

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import jp.handwriting.note.editor.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import androidx.lifecycle.viewModelScope
import org.junit.Assert.*
import org.junit.Test

class Format3OnlyStorageTest {
    @Test fun selectingCurrentExternalFolderListsOnceForPublicationAndReceive() = runBlocking {
        withDestination { context, folder, scope, provider, tree ->
            val storage = NotebookStorage(context, folder, scope)
            storage.initialize()
            val local = storage.noteFiles().create("Local note")
            val peer = ImmutableNoteStore(File(folder, "peer"))
            val incoming = peer.create(NoteInfo(UUID.randomUUID().toString(), "Peer note", 0, 0))
            IndexedExternalTransport(peer, PackedDocumentDirectory(context.contentResolver, tree, IndexedExternalTransport.DIRECTORY_NAME)).publish(incoming)
            val settings = LibraryPreferencesFile(File(folder, "library.hwp"))
            val grid = !settings.read().grid
            var flushes = 0
            var updates = 0
            storage.beforeExternalSave = {
                flushes++
                settings.write(settings.read().copy(grid = grid))
            }
            storage.onRemoteUpdate = { updates++ }
            val treeId = DocumentsContract.getTreeDocumentId(tree)
            fun count(mode: String) = context.contentResolver.call(provider, "test-count-format3-queries", treeId,
                android.os.Bundle().apply { putString("mode", mode) })!!.getInt("count")
            count("start")
            try {
                storage.change(tree)
                assertTrue(storage.awaitSync())
                assertEquals(0, count("read"))
                assertEquals(1, flushes)
                assertEquals(1, updates)
                assertEquals(grid, settings.read().grid)
                assertFalse(File(folder, ".notes-pending").exists())
                val reopened = NotebookStorage(context, folder, scope)
                assertTrue(reopened.initialize())
                val stored = reopened.noteFiles().format3.store
                assertNotNull(stored.current(local.info.id))
                assertEquals(incoming.id, stored.current(incoming.info.id)?.id)
            } finally { count("stop") }
        }
    }

    @Test fun failedInitialExternalPublicationKeepsPendingAndSkipsReceiveUpdate() = runBlocking {
        withDestination { context, folder, scope, provider, tree ->
            val storage = NotebookStorage(context, folder, scope)
            storage.initialize()
            val local = storage.noteFiles().create("Local note")
            var updates = 0
            storage.onRemoteUpdate = { updates++ }
            fun failWrites(fail: Boolean) = context.contentResolver.call(provider, "test-fail-writes", null,
                android.os.Bundle().apply { putBoolean("fail", fail) })
            failWrites(true)
            try {
                val error = runCatching { storage.change(tree) }.exceptionOrNull()
                assertEquals(AppMessages.text(R.string.wait_note), error?.message)
                assertEquals(0, updates)
                assertTrue(File(folder, ".notes-pending").exists())
                assertTrue(storage.contains(local.info.id))
                assertEquals(tree, storage.uri)
            } finally { failWrites(false) }
        }
    }

    @Test fun initialReceiveFailureStillAcknowledgesSuccessfulPublication() = runBlocking {
        withDestination { context, folder, scope, _, tree ->
            val storage = NotebookStorage(context, folder, scope)
            storage.initialize()
            val local = storage.noteFiles().create("Local note")
            val peer = ImmutableNoteStore(File(folder, "peer"))
            val incoming = peer.create(NoteInfo(UUID.randomUUID().toString(), "Incomplete note", 0, 0))
            val remoteRoot = PackedDocumentDirectory(context.contentResolver, tree, IndexedExternalTransport.DIRECTORY_NAME)
            IndexedExternalTransport(peer, remoteRoot).publish(incoming)
            val packsDir = remoteRoot.directory("packs")
            packsDir.childDirectories().forEach { shard ->
                val shardFiles = packsDir.directory(shard).files()
                shardFiles.names().forEach(shardFiles::delete)
            }
            var updates = 0
            storage.onRemoteUpdate = { updates++ }

            val error = runCatching { storage.change(tree) }.exceptionOrNull()
            assertEquals("Incomplete incoming state; previous state has been retained", error?.message)
            assertEquals(1, updates)
            assertFalse(File(folder, ".notes-pending").exists())
            assertFalse(storage.contains(incoming.info.id))
            assertFalse(storage.awaitSync())
            assertTrue(remoteRoot.directory("notes").directory(local.info.id).files().names().any { it.startsWith("commit-") })
        }
    }

    @Test fun noteSavedDuringDestinationSelectionIsIncludedBeforeSelectionReturns() = runBlocking {
        withDestination { context, folder, scope, provider, tree ->
            val storage = NotebookStorage(context, folder, scope)
            storage.initialize()
            val initial = storage.noteFiles().create("Initial note")
            val peer = ImmutableNoteStore(File(folder, "peer"))
            val incoming = peer.create(NoteInfo(UUID.randomUUID().toString(), "Peer note", 0, 0))
            val remoteRoot = PackedDocumentDirectory(context.contentResolver, tree, IndexedExternalTransport.DIRECTORY_NAME)
            IndexedExternalTransport(peer, remoteRoot).publish(incoming)
            fun holdReads(hold: Boolean) = context.contentResolver.call(provider, "test-hold-reads", null,
                android.os.Bundle().apply { putBoolean("hold", hold) })
            holdReads(true)
            val selection = async(Dispatchers.IO) { storage.change(tree) }
            try {
                withTimeout(10000) {
                    while (context.contentResolver.call(provider, "test-read-waiting", null, null)?.getBoolean("waiting") != true) delay(5)
                }
                val concurrent = storage.write { storage.noteFiles().create("Concurrent note") }
                holdReads(false)
                withTimeout(30000) { selection.await() }
                assertTrue(storage.awaitSync())
                assertEquals(setOf(initial.info.id, concurrent.info.id, incoming.info.id), storage.noteFiles().list().map { it.id }.toSet())
                assertTrue(remoteRoot.directory("notes").directory(concurrent.info.id).files().names().any { it.startsWith("commit-") })
                assertFalse(File(folder, ".notes-pending").exists())
            } finally {
                holdReads(false)
                selection.cancelAndJoin()
            }
        }
    }

    private suspend fun withDestination(test: suspend (Context, File, CoroutineScope, Uri, Uri) -> Unit) =
        isolated { context, folder, scope ->
            val resolver = context.contentResolver
            val provider = Uri.parse("content://net.neomenia.misqnotes.probe.tests.working-set")
            @Suppress("DEPRECATION")
            val tree = checkNotNull(resolver.call(provider, "test-new-tree", null, null)?.getParcelable<Uri>("tree"))
            val grant = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            resolver.takePersistableUriPermission(tree, grant)
            try { test(context, folder, scope, provider, tree) }
            finally {
                val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                DocumentsContract.deleteDocument(resolver, root)
                runCatching { resolver.releasePersistableUriPermission(tree, grant) }
            }
        }

    private suspend fun slowRemoteStartup(editSettings: Boolean, openNote: Boolean = false) = isolated { context, folder, scope ->
        val provider = Uri.parse("content://net.neomenia.misqnotes.probe.tests.working-set")
        fun control(method: String, hold: Boolean = false) = context.contentResolver.call(provider, method, null,
            android.os.Bundle().apply { putBoolean("hold", hold) })
        @Suppress("DEPRECATION")
        val tree = control("test-new-tree")!!.getParcelable<Uri>("tree")!!
        val grant = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(tree, grant)
        val models = androidx.lifecycle.ViewModelStore()
        var model: EditorViewModel? = null
        try {
            val storage = NotebookStorage(context, folder, scope); storage.initialize()
            val local = storage.noteFiles().create("local note")
            storage.change(tree); assertTrue(storage.awaitSync())
            val store = storage.noteFiles().format3.store
            val incoming = store.create(NoteInfo(UUID.randomUUID().toString(), "remote note", 2, 2))
            IndexedExternalTransport(store, PackedDocumentDirectory(context.contentResolver, tree, IndexedExternalTransport.DIRECTORY_NAME)).publish(incoming)
            control("test-hold-reads", true)
            val started = android.os.SystemClock.elapsedRealtime()
            val editor = withContext(Dispatchers.Main) {
                androidx.lifecycle.ViewModelProvider(models, androidx.lifecycle.ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also {
                    it.configureStorage(context, folder, File(folder, "ui-cache")); it.start(folder)
                }
            }
            model = editor
            withTimeout(3000) { while (editor.workspace.value.working) delay(5) }
            assertTrue(android.os.SystemClock.elapsedRealtime() - started < 3000)
            assertEquals(listOf(local.info.id), editor.workspace.value.notes.map { it.id })
            withTimeout(10000) { while (control("test-read-waiting")?.getBoolean("waiting") != true) delay(5) }
            if (editSettings) withContext(Dispatchers.Main) { editor.listGrid(false) }
            if (openNote) {
                withContext(Dispatchers.Main) { editor.openNote(local.info.id) }
                withTimeout(10000) { while (editor.workspace.value.working) delay(5) }
                assertEquals(local.info.id, editor.workspace.value.current?.id)
            }
            control("test-hold-reads", false)
            withTimeout(30000) { while (editor.workspace.value.syncing) delay(10) }
            assertNull(editor.workspace.value.syncError)
            assertFalse(editor.workspace.value.working)
            if (editSettings) {
                assertFalse(editor.library.value.value.grid)
                withTimeout(10000) { while (editor.library.value.saving) delay(10) }
                assertFalse(LibraryPreferencesFile(File(folder, "library.hwp")).read().grid)
            } else if (openNote) {
                assertEquals(local.info.id, editor.workspace.value.current?.id)
                assertEquals(listOf(local.info.id), editor.workspace.value.notes.map { it.id })
                withContext(Dispatchers.Main) { editor.closeNote() }
                withTimeout(30000) {
                    while (editor.workspace.value.working || editor.workspace.value.notes.none { it.id == incoming.info.id }) delay(10)
                }
                assertNull(editor.workspace.value.current)
                assertEquals(setOf(local.info.id, incoming.info.id), editor.workspace.value.notes.map { it.id }.toSet())
            } else {
                assertEquals(setOf(local.info.id, incoming.info.id), editor.workspace.value.notes.map { it.id }.toSet())
            }
        } finally {
            control("test-hold-reads", false)
            val job = model?.viewModelScope?.coroutineContext?.get(Job)
            withContext(Dispatchers.Main) { models.clear() }
            job?.join()
            DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
            runCatching { context.contentResolver.releasePersistableUriPermission(tree, grant) }
        }
    }
    @Test fun localListIsReadyWhileRemoteReadsWaitAndRefreshesAfterSync() = runBlocking { slowRemoteStartup(false) }
    @Test fun settingsChangedDuringStartupSyncKeepTheirLatestValue() = runBlocking { slowRemoteStartup(true) }
    @Test fun noteOpenedDuringStartupSyncStaysOpenAndReceivesNewNotesAfterClosing() = runBlocking { slowRemoteStartup(false, true) }

    @Test fun unchangedExternalHeadsKeepTheirLocalFilesAndRecoverADamagedHead() = runBlocking {
        isolated { context, folder, scope ->
            val provider = Uri.parse("content://net.neomenia.misqnotes.probe.tests.working-set")
            @Suppress("DEPRECATION")
            val tree = checkNotNull(context.contentResolver.call(provider, "test-new-tree", null, null))
                .getParcelable<Uri>("tree")!!
            val grant = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(tree, grant)
            try {
                val storage = NotebookStorage(context, folder, scope)
                storage.initialize()
                val files = storage.noteFiles()
                val notes = List(32) { files.create("Sync note $it").info.id }
                storage.change(tree)
                val heads = File(files.format3.store.directory, "heads")
                val stableFiles = (notes + Format3Library.SETTINGS_ID).map { File(heads, it) }
                val settingsFiles = listOf("library.hwp", "library.json", "palette.hwp", "tools.hwp").map { File(folder, it) }
                val timestamp = 1_700_000_000_000L
                (stableFiles + settingsFiles).forEach { assertTrue(it.setLastModified(timestamp)) }

                val samples = List(3) {
                    val started = android.os.SystemClock.elapsedRealtime()
                    storage.initializeRemote()
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    assertTrue(storage.awaitSync())
                    elapsed
                }.sorted()
                val rewritten = stableFiles.count { it.lastModified() != timestamp }
                val rewrittenSettings = settingsFiles.count { it.lastModified() != timestamp }
                InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                    putString("stream", "\nSTABLE_HEADS notes=${notes.size} rewritten=$rewritten settingsRewritten=$rewrittenSettings medianMs=${samples[1]} samplesMs=$samples\n")
                })
                assertEquals("An unchanged remote revision should keep the committed head", 0, rewritten)
                assertEquals("Identical settings should keep their existing files", 0, rewrittenSettings)

                val palette = settingsFiles.single { it.name == "palette.hwp" }
                val paletteBytes = palette.readBytes()
                palette.copyTo(File(palette.path + ".bak"), overwrite = true)
                palette.writeBytes(byteArrayOf(7))
                storage.initializeRemote()
                assertTrue(storage.awaitSync())
                assertArrayEquals(paletteBytes, palette.readBytes())

                val damaged = stableFiles.first()
                val backup = File(heads, "${damaged.name}.bak")
                val original = NoteFiles.readEnvelope(damaged)
                damaged.copyTo(backup, overwrite = true)
                damaged.writeBytes(byteArrayOf(7))
                checkNotNull(files.format3.store.current(damaged.name))
                assertTrue(storage.recovered)
                storage.initializeRemote()
                assertTrue(storage.awaitSync())
                assertArrayEquals(original, NoteFiles.readEnvelope(damaged))
                assertFalse(files.format3.store.recovered(damaged.name))
                assertFalse(storage.recovered)
            } finally {
                DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
                runCatching { context.contentResolver.releasePersistableUriPermission(tree, grant) }
            }
        }
    }

    private suspend fun isolated(test: suspend (Context, File, CoroutineScope) -> Unit) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        AppMessages.configure(base)
        val prefix = "modern-only-test-${UUID.randomUUID()}-"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences(prefix + name, mode)
            override fun getApplicationContext(): Context = this
        }
        val folder = File(base.cacheDir, "modern-only-${UUID.randomUUID()}").also { check(it.mkdir()) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try { test(context, folder, scope) }
        finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            base.deleteSharedPreferences(prefix + "note-storage")
            check(folder.canonicalFile.parentFile == base.cacheDir.canonicalFile)
            folder.deleteRecursively()
        }
    }
    private fun entry(): OrderedEdits.Entry<EditorStroke> {
        val brush = androidx.ink.brush.Brush.createWithColorIntArgb(androidx.ink.brush.StockBrushes.marker(), 0xff202b33.toInt(), 3f, .1f)
        val inputs = androidx.ink.strokes.MutableStrokeInputBatch()
            .add(androidx.ink.brush.InputToolType.STYLUS, 100f, 100f, 0L, pressure = .5f)
            .add(androidx.ink.brush.InputToolType.STYLUS, 120f, 120f, 20L, pressure = .5f)
        return OrderedEdits.Entry(1L, EditorStroke(androidx.ink.strokes.Stroke(brush, inputs)))
    }
    @Test fun freshLibrarySavesRestartsExportsAndDeletesUsingFormat3Only() = runBlocking {
        isolated { context, folder, scope ->
            val storage = NotebookStorage(context, folder, scope)
            assertFalse(storage.initialize()); assertTrue(storage.usesImmutable)
            val files = storage.noteFiles()
            val repository = NoteRepository(files, persist = { storage.write(it) })
            val empty = repository.create("new format")
            val stroke = entry()
            val manifest = empty.copy(strokes = listOf(StrokeRef(1L, stroke.value.storageId)), nextId = 2L)
            repository.save(NoteSnapshot(manifest, listOf(stroke)))
            assertFalse(File(folder, "notes").exists())
            assertFalse(File(folder, "format3-working/notes/${manifest.info.id}.misq").exists())
            val restarted = NotebookStorage(context, folder, scope)
            assertFalse(restarted.initialize()); assertTrue(restarted.usesImmutable)
            val restored = NoteRepository(restarted.noteFiles(), persist = { restarted.write(it) })
            assertEquals(stroke.value.storageId, restored.load(manifest.info.id).entries.single().value.storageId)
            val exported = File(folder, "standalone.misq")
            restored.exportNotebook(manifest.info.id, exported) {}
            MisqFile(exported, readOnlyAlias = true).validate()
            assertEquals(manifest, MisqFile(exported, readOnlyAlias = true).index().manifest)
            restored.delete(manifest.info.id)
            assertFalse(restarted.contains(manifest.info.id))
            assertTrue(manifest.info.id in restored.listWithDeleted().deleted)
        }
    }
    @Test fun editorCanCreateAndCloseItsFirstNoteWithoutALegacyListCache() = runBlocking {
        isolated { context, folder, _ ->
            val models = androidx.lifecycle.ViewModelStore()
            val model = withContext(Dispatchers.Main) {
                androidx.lifecycle.ViewModelProvider(models, androidx.lifecycle.ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also {
                    it.viewport.size(1000f, 1000f)
                    it.configureStorage(context, folder, File(folder, "ui-cache")); it.start(folder)
                }
            }
            suspend fun ready() = withTimeout(30000L) { while (model.workspace.value.working || model.ui.value.busy) delay(10L) }
            try {
                ready(); assertNull(model.workspace.value.error)
                assertTrue(model.storageLocation.value.format3)
                withContext(Dispatchers.Main) { model.createNote("first note") }
                ready(); assertNull(model.workspace.value.error)
                assertNotNull(model.workspace.value.current)
                withContext(Dispatchers.Main) { model.closeNote() }
                ready(); assertNull(model.workspace.value.error)
                assertEquals(1, model.workspace.value.notes.size)
                assertFalse(File(folder, "notes").exists())
            } finally {
                val job = model.viewModelScope.coroutineContext[Job]!!
                withContext(Dispatchers.Main) { models.clear() }; job.join()
            }
        }
    }
    @Test fun legacyStateWithoutMaterializedBodiesCannotBecomeAnEmptyLibrary() = runBlocking {
        isolated { context, folder, scope ->
            val state = File(folder, ".notes-external-state")
            state.writeText("retained legacy state")
            val hash = ContentHash.digest(state)
            val storage = NotebookStorage(context, folder, scope)
            assertThrows(IllegalStateException::class.java) { storage.initialize() }
            assertFalse(Format3Storage(folder).active)
            assertEquals(hash, ContentHash.digest(state))
        }
    }
    @Test fun missingMarkerNeverReplacesAnExistingObjectStore() = runBlocking {
        isolated { context, folder, scope ->
            val store = ImmutableNoteStore(File(folder, "format3-${UUID.randomUUID()}"))
            val root = store.create(NoteInfo(UUID.randomUUID().toString(), "retained", 1L, 1L)); store.install(root)
            val storage = NotebookStorage(context, folder, scope)
            assertThrows(IllegalStateException::class.java) { storage.initialize() }
            assertFalse(Format3Storage(folder).active)
            assertEquals(root, store.current(root.info.id))
        }
    }
    @Test fun standaloneLegacyInputIsConvertedWithoutChangingTheOriginal() = runBlocking {
        isolated { context, folder, scope ->
            val storage = NotebookStorage(context, folder, scope); storage.initialize()
            val sourceFiles = NoteFiles.open(File(folder, "legacy-input"))
            val empty = sourceFiles.create("import source")
            val stroke = entry()
            val manifest = empty.copy(strokes = listOf(StrokeRef(1L, stroke.value.storageId)), nextId = 2L)
            NoteRepository(sourceFiles).save(NoteSnapshot(manifest, listOf(stroke)))
            val source = sourceFiles.document(manifest.info.id)
            val expected = ContentHash.digest(source.file)
            val library = checkNotNull(storage.noteFiles().format3)
            storage.write { library.imported(source.file) }
            val actual = NoteRepository(storage.noteFiles()).load(manifest.info.id)
            assertEquals(manifest, actual.manifest)
            assertEquals(stroke.value.storageId, actual.entries.single().value.storageId)
            assertEquals(expected, ContentHash.digest(source.file))
            assertTrue(storage.usesImmutable)
            assertFalse(File(folder, "format3-working/notes/${manifest.info.id}.misq").exists())
        }
    }
    @Test fun choosingLegacyExternalFolderFailsBeforePublishingOrChangingSelection() = runBlocking {
        isolated { context, folder, scope ->
            val provider = Uri.parse("content://net.neomenia.misqnotes.probe.tests.working-set")
            @Suppress("DEPRECATION")
            val tree = context.contentResolver.call(provider, "test-new-tree", null, null)!!.getParcelable<Uri>("tree")!!
            val grant = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(tree, grant)
            try {
                val storage = NotebookStorage(context, folder, scope); storage.initialize()
                val name = "${UUID.randomUUID()}.misq"
                val old = PackedDocumentFiles(context.contentResolver, tree, "inkdata")
                old.names(); old.write(name, byteArrayOf(1, 2, 3))
                try { storage.change(tree); fail("legacy tree must be rejected") }
                catch (_: IllegalStateException) { }
                assertNull(storage.uri)
                assertArrayEquals(byteArrayOf(1, 2, 3), old.read(name))
                assertTrue(PackedDocumentDirectory(context.contentResolver, tree, IndexedExternalTransport.DIRECTORY_NAME).childDirectories().isEmpty())
            } finally {
                DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
                // Deleting the disposable tree may already revoke its persisted grant.
                runCatching { context.contentResolver.releasePersistableUriPermission(tree, grant) }
            }
        }
    }
}
