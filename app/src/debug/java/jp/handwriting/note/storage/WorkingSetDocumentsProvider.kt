package jp.handwriting.note.storage

import android.database.Cursor
import android.content.Intent
import android.provider.DocumentsContract
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Disposable debug-only provider. No access to the user's selected folder or production files. */
class WorkingSetDocumentsProvider : DocumentsProvider() {
    private val root get() = File(context!!.cacheDir, "working-set-provider").canonicalFile.also { it.mkdirs() }
    private var failWrites = false
    private var failReads = false
    private val remainingNullChildQueries = AtomicInteger(0)
    private val countedFormat3Folders = ConcurrentHashMap<String, AtomicInteger>()
    @Volatile private var writeGate: java.util.concurrent.CountDownLatch? = null
    @Volatile private var writeWaiting = false
    @Volatile private var readGate: java.util.concurrent.CountDownLatch? = null
    @Volatile private var readWaiting = false
    override fun onCreate() = true
    private fun file(id: String): File {
        val file = File(root, id).canonicalFile
        require(file.toPath().startsWith(root.canonicalFile.toPath()))
        return file
    }
    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: arrayOf(Root.COLUMN_ROOT_ID,
        Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS)).also { cursor ->
        cursor.addRow(cursor.columnNames.map<String, Any?> { when (it) {
            Root.COLUMN_ROOT_ID -> "test"; Root.COLUMN_DOCUMENT_ID -> "."; Root.COLUMN_TITLE -> "Working set test"
            Root.COLUMN_FLAGS -> Root.FLAG_SUPPORTS_CREATE; else -> null
        } }.toTypedArray())
    }
    private fun row(cursor: MatrixCursor, file: File) {
        cursor.addRow(cursor.columnNames.map<String, Any?> { when (it) {
            Document.COLUMN_DOCUMENT_ID -> file.relativeTo(root).invariantSeparatorsPath.ifEmpty { "." }
            Document.COLUMN_DISPLAY_NAME -> file.name
            Document.COLUMN_MIME_TYPE -> if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
            Document.COLUMN_SIZE -> file.length()
            Document.COLUMN_LAST_MODIFIED -> file.lastModified()
            Document.COLUMN_FLAGS -> if (file.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE
            else -> null
        } }.toTypedArray())
    }
    private fun cursor(projection: Array<out String>?) = MatrixCursor(projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS))
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val document = file(documentId)
        if (!document.exists()) throw FileNotFoundException(documentId)
        return cursor(projection).also { row(it, document) }
    }
    override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path {
        val parent = parentDocumentId?.let(::file) ?: root
        val child = file(childDocumentId)
        if (!child.exists() || !child.toPath().startsWith(parent.toPath())) throw FileNotFoundException(childDocumentId)
        val path = mutableListOf<String>()
        var current = child
        while (true) {
            path.add(current.relativeTo(root).invariantSeparatorsPath.ifEmpty { "." })
            if (current == parent) break
            current = checkNotNull(current.parentFile)
        }
        return DocumentsContract.Path(if (parentDocumentId == null) "test" else null, path.asReversed())
    }
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor? {
        countedFormat3Folders[parentDocumentId]?.incrementAndGet()
        if (remainingNullChildQueries.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) return null
        val parent = file(parentDocumentId)
        val config = File(parent, ".virtual-object-count")
        if (config.isFile) {
            val objects = config.readText().trim().toInt().also { require(it in 0..150000) }
            val columns = projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
            val real = cursor(columns).also { result -> parent.listFiles().orEmpty()
                .filter { it != config }.forEach { row(result, it) } }
            // Generate unrelated names lazily: no 150,000-row MatrixCursor or physical files.
            val virtual = object : android.database.AbstractCursor() {
                override fun getCount() = objects * 2
                override fun getColumnNames() = columns
                override fun getString(column: Int): String? {
                    val hash = "f" + (position / 2).toString(16).padStart(63, '0')
                    val name = (if (position % 2 == 0) "object-" else "seal-") + hash + "-00000000-0000-0000-0000-000000000000"
                    return when (columns[column]) {
                        Document.COLUMN_DOCUMENT_ID -> "$parentDocumentId/$name"
                        Document.COLUMN_DISPLAY_NAME -> name
                        Document.COLUMN_MIME_TYPE -> "application/octet-stream"
                        else -> null
                    }
                }
                override fun isNull(column: Int) = getString(column) == null
                override fun getShort(column: Int): Short = 0
                override fun getInt(column: Int) = 0
                override fun getLong(column: Int) = 0L
                override fun getFloat(column: Int) = 0f
                override fun getDouble(column: Int) = 0.0
            }
            return android.database.MergeCursor(arrayOf(real, virtual))
        }
        return cursor(projection).also { result -> parent.listFiles().orEmpty().forEach { row(result, it) } }
    }
    override fun isChildDocument(parentDocumentId: String, documentId: String) = file(documentId).toPath().startsWith(file(parentDocumentId).toPath())
    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        if (failWrites) throw FileNotFoundException("Simulated unavailable external folder")
        require(displayName.isNotEmpty() && displayName !in listOf(".", "..") && !displayName.contains('/') && !displayName.contains('\\'))
        val target = File(file(parentDocumentId), displayName)
        check(!target.exists())
        check(if (mimeType == Document.MIME_TYPE_DIR) target.mkdir() else target.createNewFile())
        return target.relativeTo(root).invariantSeparatorsPath
    }
    override fun deleteDocument(documentId: String) {
        if (failWrites) throw FileNotFoundException("Simulated unavailable external folder")
        val target = file(documentId); check(target != root.canonicalFile); check(target.deleteRecursively())
    }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (failReads && mode == "r") throw FileNotFoundException("Simulated unavailable external reads")
        if (failWrites && mode != "r") throw FileNotFoundException("Simulated unavailable external folder")
        if (mode == "r") readGate?.let { gate ->
            readWaiting = true
            try { check(gate.await(30, java.util.concurrent.TimeUnit.SECONDS)) { "Timed out waiting for test read release" } }
            finally { readWaiting = false }
        }
        if (mode != "r") writeGate?.let { gate ->
            writeWaiting = true
            try { check(gate.await(30, java.util.concurrent.TimeUnit.SECONDS)) { "Timed out waiting for test write release" } }
            finally { writeWaiting = false }
        }
        return ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "test-count-format3-queries") {
            val id = checkNotNull(arg)
            require(UUID.fromString(id).toString() == id)
            val folder = "$id/misq-v3"
            return Bundle().apply {
                putInt("count", when (extras?.getString("mode")) {
                    "start" -> { countedFormat3Folders[folder] = AtomicInteger(); 0 }
                    "stop" -> countedFormat3Folders.remove(folder)?.get() ?: 0
                    else -> countedFormat3Folders[folder]?.get() ?: 0
                })
            }
        }
        if (method == "test-fail-writes") { failWrites = extras!!.getBoolean("fail"); return Bundle() }
        if (method == "test-fail-reads") { failReads = extras!!.getBoolean("fail"); return Bundle() }
        if (method == "test-null-child-queries") { remainingNullChildQueries.set(extras!!.getInt("count")); return Bundle() }
        if (method == "test-hold-reads") {
            readGate?.countDown()
            readGate = if (extras!!.getBoolean("hold")) java.util.concurrent.CountDownLatch(1) else null
            return Bundle()
        }
        if (method == "test-read-waiting") return Bundle().apply { putBoolean("waiting", readWaiting) }
        if (method == "test-hold-writes") {
            writeGate?.countDown()
            writeGate = if (extras!!.getBoolean("hold")) java.util.concurrent.CountDownLatch(1) else null
            return Bundle()
        }
        if (method == "test-write-waiting") return Bundle().apply { putBoolean("waiting", writeWaiting) }
        if (method == "test-new-tree") {
            val id = java.util.UUID.randomUUID().toString(); check(File(root, id).mkdir())
            val tree = DocumentsContract.buildTreeDocumentUri("net.neomenia.misqnotes.probe.tests.working-set", id)
            context!!.grantUriPermission("net.neomenia.misqnotes.probe", tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            return Bundle().apply { putParcelable("tree", tree) }
        }
        return super.call(method, arg, extras)
    }
}
