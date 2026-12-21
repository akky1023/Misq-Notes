package jp.handwriting.note.storage

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** SAF object transport confined to the explicitly selected subdirectory. */
internal class PackedDocumentFiles(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val directoryName: String,
    // A known ID only proves this name is unambiguous on a file-system-backed provider.
    private val uniqueSiblingNames: Boolean = tree.authority == "com.android.externalstorage.documents",
    private val retryDelayMillis: Long = 250L,
    private val directLookup: Boolean = false,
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
    private val directoryColumns = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    )

    private fun <T> retryOnNull(description: String, attempts: Int = QUERY_RETRY_ATTEMPTS, action: () -> T?): T {
        var remaining = attempts
        while (true) {
            val value = action()
            if (value != null) return value
            if (--remaining <= 0) throw IOException(description)
            if (retryDelayMillis > 0L) {
                try {
                    Thread.sleep(retryDelayMillis)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException(description).apply { initCause(interrupted) }
                }
            }
        }
    }

    private inline fun <T> queryChildren(parent: Uri, read: (Cursor) -> T): T {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        return retryOnNull("External storage query returned null: $directoryName") {
            resolver.query(uri, columns, null, null, null)
        }.use(read)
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

    private fun directChildId(parent: Uri, name: String): String {
        val parentId = DocumentsContract.getDocumentId(parent)
        return when {
            parentId.endsWith(":") || parentId.endsWith("/") -> "$parentId$name"
            else -> "$parentId/$name"
        }
    }

    private fun findDirectChild(parent: Uri, name: String, directoryOnly: Boolean): Uri? {
        if (!uniqueSiblingNames) return null
        val candidate = DocumentsContract.buildDocumentUriUsingTree(root, directChildId(parent, name))
        return try {
            resolver.query(candidate, directoryColumns, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && cursor.getString(1) == name &&
                    (!directoryOnly || cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)) candidate
                else null
            }
        } catch (error: Exception) {
            if (error is CancellationException || error is OperationCanceledException) throw error
            null
        }
    }

    private fun locate(create: Boolean): Uri? {
        if (directoryName.isEmpty()) return root
        var parent = root
        for (name in directoryName.split('/')) {
            require(name.isNotBlank() && name != "." && name != "..")
            val direct = findDirectChild(parent, name, directoryOnly = true)
            if (direct != null) {
                parent = direct
                continue
            }
            val found = if (uniqueSiblingNames) null else queryChildren(parent) { cursor ->
                var id: String? = null
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == name) id = cursor.getString(0)
                }
                id?.let { DocumentsContract.buildDocumentUriUsingTree(parent, it) }
            }
            parent = found ?: if (create) {
                DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
                    ?: findDirectChild(parent, name, directoryOnly = true)
                    ?: throw IOException("Failed to create external directory: $name")
            } else return null
        }
        return parent
    }

    @Synchronized internal fun childDirectoryNames(): Set<String> {
        val parent = folder ?: locate(false).also { folder = it } ?: return emptySet()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        return retryOnNull("External storage query returned null: $directoryName") {
            resolver.query(uri, directoryColumns, null, null, null)
        }.use { cursor ->
            val result = HashSet<String>()
            while (cursor.moveToNext()) {
                if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    cursor.getString(1)?.let(result::add)
                }
            }
            Collections.unmodifiableSet(result)
        }
    }

    internal fun hasChildDirectory(name: String): Boolean {
        val parent = folder ?: locate(false).also { folder = it } ?: return false
        if (uniqueSiblingNames) return findDirectChild(parent, name, directoryOnly = true) != null
        return name in childDirectoryNames()
    }

    private fun uri(name: String): Uri {
        known[name]?.let { return DocumentsContract.buildDocumentUriUsingTree(root, it.id) }
        if (directLookup) {
            val parent = folder ?: locate(false).also { folder = it }
                ?: throw NoSuchElementException("Unknown external document: $name")
            if (uniqueSiblingNames) {
                val direct = findDirectChild(parent, name, directoryOnly = false)
                    ?: throw NoSuchElementException("Unknown external document: $name")
                known.add(Document(name, DocumentsContract.getDocumentId(direct)))
                return direct
            }
            names()
            known[name]?.let { return DocumentsContract.buildDocumentUriUsingTree(root, it.id) }
        }
        throw NoSuchElementException("Unknown external document: $name")
    }
    override fun openRead(name: String): InputStream {
        val target = uri(name)
        return retryOnNull("Failed to open external document for reading: $name") {
            resolver.openInputStream(target)
        }
    }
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
        val targetFolder = folder ?: (locate(true) ?: throw IOException("Failed to locate external directory: $directoryName")).also { folder = it }
        val uri = DocumentsContract.createDocument(resolver, targetFolder, "application/octet-stream", name)
            ?: throw IOException("Failed to create external document: $name")
        val output = resolver.openOutputStream(uri, "w")
            ?: throw IOException("Failed to open external document for writing: $name")
        output.use { stream -> input.copyTo(stream, 8192); stream.flush() }
        known.add(Document(name, DocumentsContract.getDocumentId(uri)))
    }
    @Synchronized override fun delete(name: String) {
        val target = known[name]?.let { DocumentsContract.buildDocumentUriUsingTree(root, it.id) }
            ?: if (directLookup) runCatching { uri(name) }.getOrNull() else null
        target?.let {
            check(DocumentsContract.deleteDocument(resolver, it))
            known.remove(name)
        }
    }

    companion object {
        private const val QUERY_RETRY_ATTEMPTS = 3
    }
}

internal class PackedDocumentDirectory(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val directoryName: String = "",
    private val uniqueSiblingNames: Boolean = tree.authority == "com.android.externalstorage.documents",
    private val retryDelayMillis: Long = 250L,
) : RemoteDirectory {
    private val children = ConcurrentHashMap<String, PackedDocumentDirectory>()
    private val packed by lazy {
        PackedDocumentFiles(
            resolver = resolver,
            tree = tree,
            directoryName = directoryName,
            uniqueSiblingNames = uniqueSiblingNames,
            retryDelayMillis = retryDelayMillis,
            directLookup = true,
        )
    }

    override fun childDirectories(): Set<String> = packed.childDirectoryNames()

    override fun hasChildDirectory(name: String): Boolean = packed.hasChildDirectory(name)

    override fun directory(name: String): RemoteDirectory {
        require(name.isNotBlank() && name != "." && name != ".." && !name.contains('/'))
        return children.computeIfAbsent(name) {
            val childPath = if (directoryName.isEmpty()) name else "$directoryName/$name"
            PackedDocumentDirectory(resolver, tree, childPath, uniqueSiblingNames, retryDelayMillis)
        }
    }

    override fun files(): PackedFiles = packed
}
