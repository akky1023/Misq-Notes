package jp.handwriting.note.storage

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** SAF object transport confined to the explicitly selected subdirectory. */
internal class PackedDocumentFiles(
    private val resolver: ContentResolver,
    tree: Uri,
    private val directoryName: String,
    // A known ID only proves this name is unambiguous on a file-system-backed provider.
    private val uniqueSiblingNames: Boolean = tree.authority == "com.android.externalstorage.documents",
) : PackedFiles {
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    @Volatile private var folder: Uri? = null
    private data class Document(val name: String, val id: String)
    private class Inventory(val listed: Map<String, Document> = emptyMap()) {
        // Keep the listing immutable so previously returned name sets stay usable after writes.
        private val created = ConcurrentHashMap<String, Document>()
        private val deleted = ConcurrentHashMap.newKeySet<String>()

        operator fun get(name: String): Document? = created[name] ?: listed[name]?.takeUnless { name in deleted }

        fun add(document: Document) {
            created[document.name] = document
            deleted.remove(document.name)
        }

        fun remove(name: String) {
            if (name in listed) deleted.add(name)
            created.remove(name)
        }
    }

    @Volatile private var known = Inventory()
    private val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)

    private inline fun <T> queryChildren(parent: Uri, read: (Cursor) -> T): T {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        return checkNotNull(resolver.query(uri, columns, null, null, null)).use(read)
    }

    @Synchronized override fun names(): Set<String> {
        val parent = folder ?: locate(false).also { folder = it }
        val previous = known
        val listed = if (parent == null) emptyMap() else queryChildren(parent) { cursor ->
            val documents = HashMap<String, Document>()
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)
                val id = cursor.getString(0)
                val document = previous.listed[name]?.takeIf { it.id == id } ?: Document(name, id)
                documents[document.name] = document
            }
            documents
        }
        known = Inventory(listed)
        return Collections.unmodifiableSet(listed.keys)
    }

    override fun isStillListed(name: String): Boolean {
        if (!uniqueSiblingNames) return false
        val parent = folder ?: return false
        val document = known[name] ?: return false
        val uri = DocumentsContract.buildDocumentUriUsingTree(root, document.id)
        return try {
            val matchesName = resolver.query(uri, columns, null, null, null)?.use { cursor ->
                !cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                    cursor.moveToFirst() && cursor.getString(0) == document.id && cursor.getString(1) == name
            } == true
            if (!matchesName) return false
            val path = DocumentsContract.findDocumentPath(resolver, uri)?.path ?: return false
            path.lastOrNull() == document.id && path.getOrNull(path.lastIndex - 1) == DocumentsContract.getDocumentId(parent)
        } catch (error: Exception) {
            if (error is CancellationException || error is OperationCanceledException) throw error
            false
        }
    }

    private fun locate(create: Boolean): Uri? {
        var parent = root
        for (name in directoryName.split('/')) {
            require(name.isNotBlank() && name != "." && name != "..")
            val id = queryChildren(parent) { cursor ->
                var found: String? = null
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == name) found = cursor.getString(0)
                }
                found
            }
            parent = id?.let { DocumentsContract.buildDocumentUriUsingTree(parent, it) } ?: if (create) checkNotNull(DocumentsContract.createDocument(
                resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)) else return null
        }
        return parent
    }
    private fun uri(name: String): Uri {
        val document = known[name] ?: throw NoSuchElementException("Unknown external document: $name")
        return DocumentsContract.buildDocumentUriUsingTree(root, document.id)
    }
    override fun openRead(name: String): InputStream = checkNotNull(resolver.openInputStream(uri(name)))
    override fun read(name: String): ByteArray = openRead(name).use { input ->
        val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer); if (count < 0) break
            check(output.size().toLong() + count <= 512L * 1024 * 1024)
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
    @Synchronized override fun write(name: String, bytes: ByteArray) {
        if (known[name] != null) { check(digest(name) == ContentHash.digest(bytes)); return }
        bytes.inputStream().use { writeStream(name, it) }
    }
    @Synchronized override fun writeStream(name: String, input: InputStream) {
        check(known[name] == null)
        if (folder == null) folder = checkNotNull(locate(true))
        val uri = checkNotNull(DocumentsContract.createDocument(resolver, checkNotNull(folder), "application/octet-stream", name))
        checkNotNull(resolver.openOutputStream(uri, "w")).use { output -> input.copyTo(output, 8192); output.flush() }
        known.add(Document(name, DocumentsContract.getDocumentId(uri)))
    }
    @Synchronized override fun delete(name: String) { known[name]?.let { check(DocumentsContract.deleteDocument(resolver,
        DocumentsContract.buildDocumentUriUsingTree(root, it.id))); known.remove(name) } }
}
