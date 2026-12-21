package jp.handwriting.note.storage

import android.content.Context
import android.net.Uri
import java.io.File
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal data class SettingsVersion(val id: String, val local: Boolean, val folders: Int, val locations: Int)

/** Daily persistence uses Format 3 only. Standalone MISQ0002 files are used only for exchange and conflict review. */
internal class NotebookStorage(private val context: Context, private val directory: File, private val scope: CoroutineScope) {
    private var format3: Format3Library? = null
    private var format3Uri: Uri? = null
    private var format3Transport: IndexedExternalTransport? = null
    internal val usesImmutable get() = format3 != null
    @Volatile var settingsVersions: List<SettingsVersion> = emptyList()
        private set
    private val pending = File(directory, ".notes-pending")
    private val editSession = File(directory, ".note-edit-session")
    private val editSessionBackup = File(directory, ".note-edit-session.bak")
    private data class PreparedEdit(val base: String, val root: String)
    private data class Draft(val note: String, val openingRoot: String?, val prepared: PreparedEdit? = null)
    private var draft: Draft? = null
    @Volatile private var active: String? = null
    private var version = 0L
    @Volatile private var connection: Job? = null
    private var remoteRefreshRequested = false
    private class DestinationSync {
        var incoming: IncomingResult? = null
    }
    private data class IncomingResult(val version: Long, val checkedIncoming: Boolean, val error: String?)
    private var destinationSync: DestinationSync? = null
    private val destinationChanges = Mutex()
    private val externalMode = MutableStateFlow(false)
    private val connectionState = MutableStateFlow(SaveState())
    var beforeExternalSave: suspend () -> Unit = {}
    var onRemoteUpdate: suspend () -> Unit = {}
    @Volatile var localSettingsEdited = false
        private set
    @Volatile var settingsRevision = 0L
        private set
    @Synchronized fun settingsEdited() { localSettingsEdited = true; settingsRevision++; version++ }
    @Synchronized fun settingsSaved() { localSettingsEdited = false }
    private val queue = SaveQueue(scope, batchMillis = 750L) { _: Unit ->
        beforeExternalSave()
        withContext(Dispatchers.IO) { saveToExternal() }
    }
    val syncState = combine(queue.state, connectionState, externalMode) { save, connect, external ->
        if (!external) SaveState() else save.copy(saving = save.saving || connect.saving, error = connect.error ?: save.error)
    }
    val uri: Uri? get() = format3Uri
    val label: String get() = if (uri == null) AppMessages.text(R.string.storage_default)
        else context.getSharedPreferences("note-storage", Context.MODE_PRIVATE).getString("format3-label", null) ?: AppMessages.text(R.string.storage_selected)
    val recovered get() = format3?.store?.hasRecoveredHead() == true
    var blockedByRemoteChange = false
        private set

    fun initialize(): Boolean {
        val storage = Format3Storage(directory)
        val preferences = context.getSharedPreferences("note-storage", Context.MODE_PRIVATE)
        if (!storage.active) {
            // A missing marker must never turn an existing library into an empty one.
            val legacy = preferences.getString("tree", null) != null ||
                listOf(".notes-external-state", ".notes-sync-base", ".notes-pending", ".notes-external-switch").any { File(directory, it).exists() } ||
                File(directory, "notes").listFiles().orEmpty().any {
                    (it.isFile && it.extension == "misq") || (it.isDirectory && File(it, "manifest.hwn").isFile)
                } || directory.listFiles().orEmpty().any { it.isDirectory && it.name.matches(Regex("format3-[a-f0-9-]{36}")) }
            check(!legacy) { AppMessages.text(R.string.storage_legacy_unsupported) }
            storage.create()
        }
        format3Uri = preferences.getString("format3-tree", null)?.let(Uri::parse)
        val store = storage.open()
        format3 = Format3Library(store, File(directory, "format3-working/notes").also { check(it.isDirectory || it.mkdirs()) })
        draft = readDraft()
        // The previous editor is gone after a process restart. Seal its last durable autosave.
        finishEditSession(requestSync = false)
        externalMode.value = uri != null
        return uri != null
    }
    suspend fun initializeRemote() {
        val failure = try {
            withContext(Dispatchers.IO) { syncFormat3(incoming = true) }
            null
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { error.localizedMessage }
        finishRemoteUpdate(failure)
    }

    private suspend fun finishRemoteUpdate(syncError: String?) {
        val failure = try {
            onRemoteUpdate()
            syncError
        }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { syncError ?: error.localizedMessage }
        connectionState.value = SaveState(error = failure)
    }
    @Synchronized fun <T> write(block: () -> T): T {
        checkNotNull(format3) { AppMessages.text(R.string.storage_legacy_unsupported) }
        if (uri != null) markPending()
        version++
        val result = block()
        if (uri != null) queue.request(Unit)
        return result
    }
    @Synchronized fun writeDraft(id: String, block: () -> Unit) {
        val library = checkNotNull(format3)
        if (draft?.prepared != null) finishEditSession()
        check(draft == null || draft?.note == id)
        if (draft == null) persistDraft(Draft(id, library.store.current(id)?.id))
        block()
    }

    @Synchronized fun hasDraft(id: String): Boolean = draft?.note == id

    @Synchronized fun finishEditSession() = finishEditSession(requestSync = true)

    private fun finishEditSession(requestSync: Boolean) {
        val session = draft ?: return
        val library = checkNotNull(format3)
        val prepared = session.prepared ?: run {
            val current = library.store.current(session.note)
            if (current?.id == session.openingRoot) {
                clearDraft()
                return
            }
            val base = session.openingRoot
                ?: library.store.create(checkNotNull(current).info.let { it.copy(updatedAt = it.createdAt) }).id
            val root = library.prepareEditSession(session.note, base)
            PreparedEdit(base, root.id).also { persistDraft(session.copy(prepared = it)) }
        }
        val publish = uri != null && session.openingRoot != prepared.root
        if (publish) markPending()
        val root = library.store.root(prepared.root)
        check(root.info.id == session.note)
        library.installEditSession(root, prepared.base)
        clearDraft()
        if (publish) {
            version++
            if (requestSync) queue.request(Unit)
        }
    }

    private fun persistDraft(session: Draft) {
        val json = JSONObject().put("note", session.note).put("openingRoot", session.openingRoot ?: JSONObject.NULL)
        session.prepared?.let { json.put("base", it.base).put("root", it.root) }
        NoteFiles.atomicWrite(editSession, json.toString().toByteArray(Charsets.UTF_8))
        syncNoteDirectory(directory)
        draft = session
    }

    private fun readDraft(): Draft? {
        val file = when {
            editSession.exists() -> editSession
            editSessionBackup.exists() -> editSessionBackup
            else -> return null
        }
        val json = JSONObject(String(NoteFiles.readEnvelope(file), Charsets.UTF_8))
        val note = json.getString("note")
        require(java.util.UUID.fromString(note).toString() == note)
        val openingRoot = if (json.isNull("openingRoot")) null else json.getString("openingRoot")
        val prepared = if (json.has("root")) PreparedEdit(json.getString("base"), json.getString("root")) else null
        return Draft(note, openingRoot, prepared)
    }

    private fun clearDraft() {
        // Remove the fallback first so a stopped process cannot revive a completed draft.
        check(!editSessionBackup.exists() || editSessionBackup.delete())
        check(!editSession.exists() || editSession.delete())
        syncNoteDirectory(directory)
        draft = null
    }

    private fun markPending() {
        if (!pending.exists()) {
            java.io.FileOutputStream(pending).use { it.write(1); it.fd.sync() }
            syncNoteDirectory(directory)
        }
    }
    fun noteFiles(): NoteFiles {
        val library = checkNotNull(format3) { AppMessages.text(R.string.storage_legacy_unsupported) }
        return NoteFiles(File(directory, "format3-working/notes"), library)
    }
    @Synchronized fun contains(id: String) = format3?.contains(id) == true
    @Synchronized fun ensure(id: String) {
        checkNotNull(format3).export(id, File(directory, "format3-working/notes/$id.misq"))
    }
    @Synchronized fun keepOpen(id: String?) {
        active = id
        if (id == null && uri != null) retryPending()
    }
    @Synchronized fun startBackground() {
        // Local heads are usable immediately; remote discovery must not block the list.
        retryPending()
    }
    suspend fun awaitSync(): Boolean {
        if (uri == null) return true
        connection?.join()
        if (connectionState.value.error != null) return false
        while (true) {
            val generation = queue.state.value.latest
            if (!queue.flush(generation)) return false
            if (!pending.exists()) return true
            if (queue.state.value.latest <= generation) return false
        }
    }
    @Synchronized fun retryPending() {
        if (uri == null) return
        remoteRefreshRequested = true
        if (connection != null) return
        connection = scope.launch(Dispatchers.IO) {
            while (true) {
                val generation = synchronized(this@NotebookStorage) {
                    if (!remoteRefreshRequested || uri == null) {
                        connection = null
                        return@launch
                    }
                    remoteRefreshRequested = false
                    connectionState.value = SaveState(saving = true)
                    val state = queue.state.value
                    if (state.failed == state.latest && state.latest > state.saved && !state.saving) queue.retry()
                    queue.state.value.latest
                }
                if (queue.await(generation)) initializeRemote()
                else connectionState.value = SaveState()
            }
        }
    }
    @android.annotation.SuppressLint("UseKtx")
    suspend fun change(tree: Uri?): Unit = destinationChanges.withLock {
        checkNotNull(format3) { AppMessages.text(R.string.storage_legacy_unsupported) }
        finishEditSession()
        if (tree != null) {
            val remoteRoot = PackedDocumentDirectory(context.contentResolver, tree)
            val hasV4Notes = remoteRoot.hasChildDirectory(IndexedExternalTransport.DIRECTORY_NAME) &&
                remoteRoot.directory(IndexedExternalTransport.DIRECTORY_NAME).directory("notes").childDirectories()
                    .any { it != Format3Library.SETTINGS_ID }
            // Never bulk-list a legacy misq-v3 directory (it can exceed ExternalStorageProvider's heap limit).
            val hasModern = hasV4Notes || remoteRoot.hasChildDirectory("misq-v3")
            val oldNotes = if (hasModern || !remoteRoot.hasChildDirectory("inkdata")) emptySet()
                else PackedDocumentFiles(context.contentResolver, tree, "inkdata").names()
            val oldPacked = if (hasModern || !remoteRoot.hasChildDirectory("packed-v1")) emptySet()
                else PackedDocumentFiles(context.contentResolver, tree, "packed-v1").names()
            check(hasModern || (oldNotes.none { it.endsWith(".misq") } && oldPacked.isEmpty())) {
                AppMessages.text(R.string.storage_legacy_unsupported)
            }
        }
        connection?.join()
        queue.await(queue.state.value.latest)
        val library = checkNotNull(format3)
        // Once external permission can change, every retained generation must be local.
        withContext(Dispatchers.IO) { library.store.allRoots().forEach { root ->
            library.store.closure(root).forEach { id -> library.store.openObject(id).use { input ->
                val buffer = ByteArray(8192); while (input.read(buffer) >= 0) currentCoroutineContext().ensureActive()
            } }
            library.store.verify(root)
        } }
        val preferences = context.getSharedPreferences("note-storage", Context.MODE_PRIVATE)
        check(preferences.edit().putString("format3-tree", tree?.toString()).putString("format3-label", tree?.toString()).commit())
        val selection = tree?.let { DestinationSync() }
        try {
            synchronized(this) {
                format3Uri = tree
                format3Transport = null
                externalMode.value = tree != null
                destinationSync = selection
                if (selection != null) write {}
            }
            if (selection != null) {
                check(awaitSync()) { AppMessages.text(R.string.wait_note) }
                val result = synchronized(this) {
                    selection.incoming?.takeIf { it.version == version && (it.checkedIncoming || active != null) }
                }
                if (result == null) initializeRemote() else finishRemoteUpdate(result.error)
                check(connectionState.value.error == null) { checkNotNull(connectionState.value.error) }
            }
        } finally {
            synchronized(this) { destinationSync = null }
        }
    }

    private fun saveToExternal() {
        val selection = synchronized(this) { destinationSync?.takeIf { it.incoming == null } }
        if (selection == null) {
            syncFormat3(incoming = false)
            return
        }
        var result: IncomingResult? = null
        try {
            syncFormat3(incoming = true) { publishedVersion, checkedIncoming ->
                clearPending(publishedVersion)
                result = IncomingResult(publishedVersion, checkedIncoming, null)
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            val published = result ?: throw error
            result = published.copy(error = error.localizedMessage)
        }
        synchronized(this) { selection.incoming = result }
    }

    @Synchronized private fun clearPending(captured: Long) {
        if (captured == version) pending.delete()
    }

    private fun format3Settings(): ByteArray {
        val library = LibraryPreferencesFile(File(directory, "library.hwp")).read()
        val folders = LibraryJson.envelope(NotebookFolders.encode(library))
        val palettes = SavedColors(File(directory, "palette.hwp")).read()
        val tools = ToolPreferencesFile(File(directory, "tools.hwp")).read()
        val presets = LibraryJson.envelope(NotebookPresets.encode(library.paper, palettes, tools))
        val base64 = java.util.Base64.getEncoder()
        return JSONObject().put("folders.hwp", base64.encodeToString(folders))
            .put("presets.hwp", base64.encodeToString(presets)).toString().toByteArray(Charsets.UTF_8)
    }
    private fun applyFormat3Settings(bytes: ByteArray) {
        val json = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        require(json.keys().asSequence().toSet() == setOf("folders.hwp", "presets.hwp"))
        val file = LibraryPreferencesFile(File(directory, "library.hwp")); val current = file.read()
        val folders = NotebookFolders.decode(LibraryJson.unwrap(java.util.Base64.getDecoder().decode(json.getString("folders.hwp"))), current)
        val presets = NotebookPresets.decode(LibraryJson.unwrap(java.util.Base64.getDecoder().decode(json.getString("presets.hwp"))))
        file.write(folders.copy(paper = presets.paper))
        SavedColors(File(directory, "palette.hwp")).write(presets.palettes)
        val tools = ToolPreferencesFile(File(directory, "tools.hwp")); tools.write(presets.applyTo(tools.read()))
    }
    private fun syncFormat3(incoming: Boolean, afterPublication: ((Long, Boolean) -> Unit)? = null) {
        val library: Format3Library; val store: ImmutableNoteStore; val roots: List<ImmutableNoteStore.Root>; val captured: Long
        synchronized(this) {
            library = checkNotNull(format3); store = library.store
            val settings = format3Settings()
            val previous = store.current(Format3Library.SETTINGS_ID)
            if (previous == null || store.thumbnail(previous)?.contentEquals(settings) != true) {
                val base = previous ?: store.create(NoteInfo(Format3Library.SETTINGS_ID, "Settings", 0, 0))
                if (previous == null) store.install(base, validate = false)
                store.install(store.saveThumbnail(base, settings), validate = false)
            }
            val session = draft
            roots = store.ids().mapNotNull { id ->
                if (session != null && id == session.note) session.openingRoot?.let(store::root) else store.current(id)
            }
            captured = version
        }
        val tree = uri ?: return
        val transport = synchronized(this) {
            format3Transport ?: IndexedExternalTransport(
                store,
                PackedDocumentDirectory(context.contentResolver, tree, IndexedExternalTransport.DIRECTORY_NAME),
                File(directory, "format3-sync-staging"),
            ).also { format3Transport = it }
        }
        if (!incoming) transport.publishAll(roots)
        else transport.withInventorySnapshot {
            roots.forEach { transport.publish(it) }
            val checkedIncoming = active == null
            afterPublication?.invoke(captured, checkedIncoming)
            if (checkedIncoming) {
                val localHeads = roots.associateBy { it.info.id }
                val noteIds = transport.noteIds()
                val received = noteIds.associateWith(transport::heads)
                for ((id, heads) in received) {
                    if (hasDraft(id)) continue
                    // UI setting changes may still be waiting in their save queues.
                    if (id == Format3Library.SETTINGS_ID && localSettingsEdited) continue
                    if (heads.size == 1) {
                        val next = heads.single()
                        synchronized(this) {
                            val current = if (version == captured) store.current(id) else return@synchronized
                            if (current?.id == localHeads[id]?.id) {
                                if (active != null || draft?.note == id ||
                                    (id == Format3Library.SETTINGS_ID && localSettingsEdited)) return@synchronized
                                if (id == Format3Library.SETTINGS_ID) applyFormat3Settings(checkNotNull(store.thumbnail(next)))
                                if (current?.id != next.id || store.recovered(id)) store.install(next, validate = false)
                            }
                        }
                    } else if (heads.size > 1) {
                        val base = heads.minBy { it.id }
                        val same = if (id == Format3Library.SETTINGS_ID) {
                            heads.all { store.thumbnail(it)!!.contentEquals(store.thumbnail(base)!!) }
                        } else {
                            heads.all { store.equivalent(base, it) }
                        }
                        if (same) {
                            synchronized(this) {
                                if (version == captured && active == null && draft?.note != id &&
                                    (id != Format3Library.SETTINGS_ID || !localSettingsEdited)) {
                                    write { store.install(store.resolve(base, heads.map { it.id }), validate = false) }
                                }
                            }
                            continue
                        }
                        // Preserve the active branch and expose the alternatives to the existing review UI.
                        if (id == Format3Library.SETTINGS_ID) {
                            val current = store.current(id)?.id
                            settingsVersions = heads.map { head ->
                                val json = JSONObject(String(checkNotNull(store.thumbnail(head)), Charsets.UTF_8))
                                val value = NotebookFolders.decode(LibraryJson.unwrap(java.util.Base64.getDecoder().decode(json.getString("folders.hwp"))))
                                SettingsVersion(head.id, head.id == current, value.folders.size, value.locations.size)
                            }.sortedWith(compareByDescending<SettingsVersion> { it.local }.thenBy { it.id })
                            throw java.io.IOException(AppMessages.text(R.string.storage_settings_conflict))
                        }
                        val folder = File(directory, "format3-working/notes").also { it.mkdirs() }
                        val current = store.current(id)
                        if (current != null) library.export(id, File(folder, "$id.misq"))
                        heads.filter { it.id != current?.id }.forEach { branch ->
                            val alias = File(folder, "branch-${branch.id.removePrefix("o-")}.misq")
                            if (!alias.exists()) store.export(branch, alias)
                        }
                        blockedByRemoteChange = true
                    }
                }
                if (!blockedByRemoteChange) {
                    runCatching { transport.pruneObsolete() }
                }
            }
        }
        clearPending(captured)
    }
    @Synchronized fun resolveSettingsVersion(id: String) {
        val library = checkNotNull(format3); val store = library.store
        require(settingsVersions.any { it.id == id })
        check(store.current(Format3Library.SETTINGS_ID)?.id == settingsVersions.firstOrNull { it.local }?.id) { AppMessages.text(R.string.conflict_version_changed) }
        val selected = store.root(id)
        val resolved = store.resolve(selected, settingsVersions.map { it.id })
        write {
            applyFormat3Settings(checkNotNull(store.thumbnail(selected)))
            store.install(resolved, validate = false)
        }
        settingsVersions = emptyList()
        connectionState.value = SaveState()
    }
}
