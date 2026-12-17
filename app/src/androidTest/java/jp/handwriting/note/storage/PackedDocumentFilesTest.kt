package jp.handwriting.note.storage

import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class PackedDocumentFilesTest {
    @Test fun externalStorageProviderSupportsKnownDocumentLookup() {
        val treeArgument = InstrumentationRegistry.getArguments().getString("externalStorageTree")
        assumeNotNull(treeArgument)
        val tree = Uri.parse(checkNotNull(treeArgument))
        require(tree.authority == "com.android.externalstorage.documents" && DocumentsContract.isTreeUri(tree))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val resolver = context.contentResolver
        check(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
        val folderName = "misq-lookup-probe-${UUID.randomUUID()}"
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val folder = checkNotNull(DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, folderName))
        try {
            val packed = PackedDocumentFiles(resolver, tree, folderName)
            val name = "lookup-日本語"
            packed.write(name, byteArrayOf(1))
            assertEquals(setOf(name), packed.names())
            assertTrue(packed.isStillListed(name))
            val second = PackedDocumentFiles(resolver, tree, folderName)
            assertEquals(setOf(name), second.names())
            second.delete(name)
            assertFalse(packed.isStillListed(name))
        } finally { check(DocumentsContract.deleteDocument(resolver, folder)) }
    }

    @Test fun knownDocumentLookupRejectsMovedAndDeletedFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val id = UUID.randomUUID().toString()
        val directory = File(context.cacheDir, "working-set-provider/$id")
        val folder = File(directory, "misq-v3")
        check(folder.mkdirs())
        val tree = DocumentsContract.buildTreeDocumentUri("net.neomenia.misqnotes.probe.tests.working-set", id)
        val packed = PackedDocumentFiles(context.contentResolver, tree, "misq-v3", uniqueSiblingNames = true)
        try {
            val original = File(folder, "moved 日本語%")
            val deleted = File(folder, "deleted")
            original.writeBytes(byteArrayOf(1))
            deleted.writeBytes(byteArrayOf(2))
            assertFalse(packed.isStillListed(original.name))
            assertEquals(setOf(original.name, deleted.name), packed.names())
            assertTrue(packed.isStillListed(original.name))
            assertTrue(packed.isStillListed(deleted.name))

            val nested = File(folder, "nested").also { check(it.mkdir()) }
            check(original.renameTo(File(nested, original.name)))
            check(deleted.delete())
            assertFalse(packed.isStillListed(original.name))
            assertFalse(packed.isStillListed(deleted.name))
            assertEquals(setOf("nested"), packed.names())
        } finally { directory.deleteRecursively() }
    }

    @Test fun listedNamesStayStableAcrossWritesAndDeletions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val id = UUID.randomUUID().toString()
        val directory = File(context.cacheDir, "working-set-provider/$id").also { check(it.mkdirs()) }
        val tree = DocumentsContract.buildTreeDocumentUri("net.neomenia.misqnotes.probe.tests.working-set", id)
        val packed = PackedDocumentFiles(context.contentResolver, tree, "misq-v3")
        try {
            val empty = packed.names()
            packed.write("first", byteArrayOf(1))
            val initial = packed.names()
            packed.delete("first")
            packed.write("first", byteArrayOf(2))
            packed.write("second", byteArrayOf(3))
            assertArrayEquals(byteArrayOf(2), packed.read("first"))
            assertArrayEquals(byteArrayOf(3), packed.read("second"))
            val updated = packed.names()
            packed.delete("second")
            assertEquals(emptySet<String>(), empty)
            assertEquals(setOf("first"), initial)
            assertEquals(setOf("first", "second"), updated)
            assertEquals(setOf("first"), packed.names())
        } finally { directory.deleteRecursively() }
    }

    @Test fun refreshedDocumentIdsPreserveEncodedNamesAndDeletion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val id = UUID.randomUUID().toString()
        val directory = File(context.cacheDir, "working-set-provider/$id").also { check(it.mkdirs()) }
        val tree = DocumentsContract.buildTreeDocumentUri("net.neomenia.misqnotes.probe.tests.working-set", id)
        val packed = PackedDocumentFiles(context.contentResolver, tree, "nested/misq-v3")
        val name = "日本語 % # + object"
        val bytes = byteArrayOf(0, 1, 2, -1)
        try {
            assertTrue(packed.names().isEmpty())
            packed.write(name, bytes)
            repeat(3) {
                assertEquals(setOf(name), packed.names())
                assertArrayEquals(bytes, packed.read(name))
            }
            val second = PackedDocumentFiles(context.contentResolver, tree, "nested/misq-v3")
            assertEquals(setOf(name), second.names())
            assertArrayEquals(bytes, second.openRead(name).use { it.readBytes() })
            second.delete(name)
            assertTrue(packed.names().isEmpty())
            packed.write(name, byteArrayOf(5))
            assertEquals(setOf(name), second.names())
            assertArrayEquals(byteArrayOf(5), second.read(name))
        } finally { directory.deleteRecursively() }
    }

    @Test fun retriesTransientNullDirectoryQueryAndThrowsIOExceptionWhenPersistent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val id = UUID.randomUUID().toString()
        val directory = File(context.cacheDir, "working-set-provider/$id").also { check(it.mkdirs()) }
        val folder = File(directory, "misq-v3").also { check(it.mkdirs()) }
        File(folder, "alpha").writeBytes(byteArrayOf(7))
        val provider = Uri.parse("content://net.neomenia.misqnotes.probe.tests.working-set")
        val tree = DocumentsContract.buildTreeDocumentUri("net.neomenia.misqnotes.probe.tests.working-set", id)
        val packed = PackedDocumentFiles(context.contentResolver, tree, "misq-v3", retryDelayMillis = 10L)
        try {
            assertEquals(setOf("alpha"), packed.names())

            context.contentResolver.call(provider, "test-null-child-queries", null, Bundle().apply { putInt("count", 2) })
            assertEquals(setOf("alpha"), packed.names())

            context.contentResolver.call(provider, "test-null-child-queries", null, Bundle().apply { putInt("count", 5) })
            val error = assertThrows(IOException::class.java) { packed.names() }
            assertFalse(error.message.orEmpty().contains("Required value was null"))
        } finally {
            context.contentResolver.call(provider, "test-null-child-queries", null, Bundle().apply { putInt("count", 0) })
            directory.deleteRecursively()
        }
    }
}
