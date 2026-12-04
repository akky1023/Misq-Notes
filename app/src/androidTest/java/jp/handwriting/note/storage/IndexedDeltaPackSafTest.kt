package jp.handwriting.note.storage

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Exercises an indexed exchange on a disposable provider tree. */
class IndexedDeltaPackSafTest {
    @Test fun receiptAndInterruptedPackLeaveTheHeadUntilACompleteCopyArrives() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val resolver = context.contentResolver
        @Suppress("DEPRECATION")
        val tree = checkNotNull(resolver.call(Uri.parse("content://net.neomenia.misqnotes.probe.tests.working-set"),
            "test-new-tree", null, null)?.getParcelable<Uri>("tree"))
        val scratch = File(context.cacheDir, "indexed-saf-${UUID.randomUUID()}").also { check(it.mkdir()) }
        val writerPacks = PackedDocumentFiles(resolver, tree, "indexed/packs")
        val writerReceipts = PackedDocumentFiles(resolver, tree, "indexed/commits")
        val readerPacks = PackedDocumentFiles(resolver, tree, "indexed/packs")
        val readerReceipts = PackedDocumentFiles(resolver, tree, "indexed/commits")
        try {
            val source = ImmutableNoteStore(File(scratch, "source"))
            val receiverFolder = File(scratch, "receiver")
            var receiver = ImmutableNoteStore(receiverFolder)
            val first = source.create(NoteInfo(UUID.randomUUID().toString(), "Indexed SAF test", 0, 0))
            val firstClosure = source.closure(first)
            val initialPack = stagePack(scratch, source, firstClosure, null)
            uploadVerified(writerPacks, initialPack, packName(initialPack.written.address, COMPLETE_COPY))
            val firstReceipt = receiptName(first)
            writerReceipts.write(firstReceipt, receiptBytes(initialPack.written))
            receive(readerPacks, readerReceipts, receiver, scratch, firstReceipt, previous = null)
            assertEquals(first.id, receiver.current(first.info.id)?.id)

            val thumbnail = ByteArray(32 * 1024 + 7) { (it % 251).toByte() }
            val second = source.saveThumbnail(first, thumbnail)
            val delta = source.closure(second, firstClosure) - firstClosure
            assertEquals(2, delta.size)
            val previous = initialPack.written.address
            val nextPack = stagePack(scratch, source, delta, previous)
            val receipt = receiptBytes(nextPack.written)
            val oldObjects = receiver.objectNames()
            fun retainsPreviousHead(advertisement: String) {
                assertThrows(IOException::class.java) {
                    receive(readerPacks, readerReceipts, receiver, scratch, advertisement, previous)
                }
                assertEquals(first.id, receiver.current(first.info.id)?.id)
                assertEquals(oldObjects, receiver.objectNames())
            }

            val tornReceipt = receiptName(second)
            writerReceipts.write(tornReceipt, receipt.copyOf(5))
            retainsPreviousHead(tornReceipt)

            val secondReceipt = receiptName(second)
            writerReceipts.write(secondReceipt, receipt)
            retainsPreviousHead(secondReceipt)

            val incomplete = packName(nextPack.written.address, INTERRUPTED_COPY)
            assertThrows(IOException::class.java) {
                InterruptedInput(nextPack.file.inputStream(), 9000).use { writerPacks.writeStream(incomplete, it) }
            }
            check(incomplete in writerPacks.names())
            val incompleteDigest = writerPacks.digest(incomplete)
            assertNotEquals(nextPack.written.address.digest, incompleteDigest)
            retainsPreviousHead(secondReceipt)

            val complete = packName(nextPack.written.address, COMPLETE_COPY)
            uploadVerified(writerPacks, nextPack, complete)
            assertEquals(incompleteDigest, writerPacks.digest(incomplete))
            assertArrayEquals(receipt, writerReceipts.read(secondReceipt))

            receiver = ImmutableNoteStore(receiverFolder)
            receive(readerPacks, readerReceipts, receiver, scratch, secondReceipt, previous)
            val installed = checkNotNull(receiver.current(second.info.id))
            assertEquals(second.id, installed.id)
            assertArrayEquals(thumbnail, receiver.thumbnail(installed))
            receiver.verify(installed)
        } finally {
            try {
                val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                check(DocumentsContract.deleteDocument(resolver, root))
            } finally { scratch.deleteRecursively() }
        }
    }

    private data class StagedPack(val file: File, val written: IndexedDeltaPack.Written)

    private fun stagePack(
        directory: File,
        source: ImmutableNoteStore,
        objects: Set<String>,
        previous: IndexedDeltaPack.Address?,
    ): StagedPack {
        val file = File.createTempFile("pack-", ".staged", directory)
        val entries = objects.map { IndexedDeltaPack.Entry(it, Math.toIntExact(File(source.directory, "objects/$it").length())) }
        val written = file.outputStream().buffered().use { output ->
            IndexedDeltaPack.write(output, IndexedDeltaPack.Index(previous, entries), open = { source.openObject(it.id) })
        }
        return StagedPack(file, written)
    }

    private fun uploadVerified(packs: PackedDocumentFiles, pack: StagedPack, name: String) {
        pack.file.inputStream().use { packs.writeStream(name, it) }
        assertEquals(pack.written.address.digest, packs.digest(name))
    }

    private fun receiptBytes(pack: IndexedDeltaPack.Written): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeUTF(pack.address.digest)
            output.writeUTF(pack.address.indexDigest)
            check(IndexedDeltaPack.writeIndex(output, pack.index) == pack.address.indexDigest)
        }
        return buffer.toByteArray()
    }

    private fun receive(
        packs: PackedDocumentFiles,
        receipts: PackedDocumentFiles,
        receiver: ImmutableNoteStore,
        directory: File,
        advertisement: String,
        previous: IndexedDeltaPack.Address?,
    ) {
        check(advertisement in receipts.names())
        val (address, advertisedIndex) = DataInputStream(receipts.openRead(advertisement)).use { input ->
            val address = IndexedDeltaPack.Address(input.readUTF(), input.readUTF())
            val index = IndexedDeltaPack.readIndex(input, address.indexDigest)
            if (input.read() != -1 || index.previous != previous) throw IOException("Invalid indexed receipt")
            address to index
        }
        val physicalCopies = packs.names().filter { it.startsWith(packPrefix(address)) }.sorted()
        for (name in physicalCopies) {
            val staging = File(directory, "receive-${UUID.randomUUID()}").also { check(it.mkdir()) }
            try {
                val index = try {
                    packs.openRead(name).use { input ->
                        IndexedDeltaPack.read(input, address, stagingOutput = { File(staging, it.id).outputStream() })
                    }
                } catch (_: IOException) { continue }
                assertEquals(advertisedIndex, index)
                receiver.batchObjectNames {
                    index.entries.forEach { entry ->
                        File(staging, entry.id).inputStream().use { receiver.importObject(entry.id, it) }
                    }
                }
                val root = receiver.root("o-${advertisement.substring(44, 108)}")
                assertEquals(advertisement.substring(7, 43), root.info.id)
                receiver.install(root)
                return
            } finally { staging.deleteRecursively() }
        }
        throw IOException("Indexed pack has not arrived or has no valid copy")
    }

    private fun receiptName(root: ImmutableNoteStore.Root) = "commit-${root.info.id}-${root.id.removePrefix("o-")}-${UUID.randomUUID()}"

    private fun packPrefix(address: IndexedDeltaPack.Address) = "pack-${address.digest}-${address.indexDigest}-"

    private fun packName(address: IndexedDeltaPack.Address, copy: String) = "${packPrefix(address)}$copy.bin"

    private class InterruptedInput(input: InputStream, private var remaining: Int) : FilterInputStream(input) {
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (remaining == 0) throw IOException("Simulated interrupted upload")
            val count = super.read(bytes, offset, minOf(remaining, length))
            if (count > 0) remaining -= count
            return count
        }
    }

    private companion object {
        const val INTERRUPTED_COPY = "00000000-0000-0000-0000-000000000000"
        const val COMPLETE_COPY = "ffffffff-ffff-ffff-ffff-ffffffffffff"
    }
}
