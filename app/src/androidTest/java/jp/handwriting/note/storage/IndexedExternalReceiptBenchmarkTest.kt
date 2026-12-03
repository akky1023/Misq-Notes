package jp.handwriting.note.storage

import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Private, disposable comparison. The indexed layout is only used within this test. */
class IndexedExternalReceiptBenchmarkTest {
    @Test fun compareFlatAndIndexedReceiptDiscovery() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureIndexedReceipts") == "true")
        val trials = (args.getString("receiptTrials") ?: "3").toInt().also { require(it in 1..10) }
        val revisions = (args.getString("receiptHistory") ?: "300").toInt().also { require(it in 1..1000) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val testId = UUID.randomUUID().toString()
        val providerRoot = File(context.cacheDir, "working-set-provider/$testId")
        val flat = File(providerRoot, "flat").also { check(it.mkdirs()) }
        val commits = File(providerRoot, "indexed/commits").also { check(it.mkdirs()) }
        val packs = File(providerRoot, "indexed/packs").also { check(it.mkdirs()) }
        val local = File(context.cacheDir, "indexed-receipt-$testId")
        val tree = DocumentsContract.buildTreeDocumentUri("net.neomenia.misqnotes.probe.tests.working-set", testId)
        fun files(path: String) = PackedDocumentFiles(context.contentResolver, tree, path)
        fun report(message: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$message\n") })
        try {
            seedBackgroundObjects(flat, packs)
            val source = ImmutableNoteStore(File(local, "source"))
            var root = source.create(NoteInfo(UUID.randomUUID().toString(), "Receipt benchmark", 0, 0))
            val history = List(revisions) { revision ->
                source.saveThumbnail(root, "thumbnail-$revision".toByteArray()).also { root = it }
            }
            val expectedClosure = source.closure(root)
            val flatBackground = flat.listFiles().orEmpty().mapTo(hashSetOf()) { it.name }
            val flatPublisher = ImmutableNoteTransport(source, files("flat"))
            flatPublisher.withInventorySnapshot { history.forEach { flatPublisher.publish(it) } }
            val flatUploads = flat.listFiles().orEmpty().filter { it.name !in flatBackground }
            assertEquals(expectedClosure.size, flatUploads.count { it.name.startsWith("object-") })
            report("RECEIPT_SEND mode=flat historyCommits=$revisions objects=${expectedClosure.size} " +
                "files=${flatUploads.size} bytes=${flatUploads.sumOf(File::length)}")

            val publisher = IndexedPublisher(source, packs, commits)
            val indexedHistory = history.map(publisher::publish)
            val indexedUploads = indexedHistory.flatMap { listOf(it.file, File(packs, it.pack.name)) }
            val indexedObjects = indexedHistory.sumOf { it.pack.index.objects.size }
            assertEquals(expectedClosure.size, indexedObjects)
            check(indexedHistory.drop(1).all { it.pack.index.objects.size == 2 })
            report("RECEIPT_SEND mode=indexed historyCommits=$revisions objects=$indexedObjects " +
                "files=${indexedUploads.size} bytes=${indexedUploads.sumOf(File::length)} " +
                "lastObjects=${indexedHistory.last().pack.index.objects.size} " +
                "lastBytes=${indexedHistory.last().file.length() + File(packs, indexedHistory.last().pack.name).length()}")

            fun indexedReceive(receiver: ImmutableNoteStore, listing: ListingMetrics) =
                readIndexed(files("indexed/commits"), files("indexed/packs"), receiver, listing)

            fun measure(mode: String, trial: Int) {
                val receiver = ImmutableNoteStore(File(local, "$mode-$trial"))
                val listing = ListingMetrics()
                val start = SystemClock.elapsedRealtimeNanos()
                val cpu = Process.getElapsedCpuTime()
                val received = if (mode == "flat") {
                    val remote = files("flat")
                    val counted = object : PackedFiles by remote {
                        override fun names(): Set<String> = listing.names(remote)
                        private fun count(name: String) {
                            if (name.startsWith("commit-")) listing.commitReads++
                            if (name.startsWith("seal-")) listing.sealReads++
                        }
                        override fun read(name: String): ByteArray {
                            count(name)
                            return remote.read(name)
                        }
                        override fun openRead(name: String): InputStream {
                            count(name)
                            return remote.openRead(name)
                        }
                    }
                    val transport = ImmutableNoteTransport(receiver, counted)
                    transport.withInventorySnapshot { transport.heads(root.info.id).single() }
                } else indexedReceive(receiver, listing).root
                val elapsed = SystemClock.elapsedRealtimeNanos() - start
                val cpuMs = Process.getElapsedCpuTime() - cpu
                val packReads = listing.packReads
                if (mode == "indexed") assertEquals(minOf(revisions, 2), packReads)
                assertEquals(root.id, received.id)
                val closure = receiver.closure(received)
                assertEquals(expectedClosure, closure)
                closure.forEach { id -> assertEquals(id, "o-${ContentHash.digest(receiver.objectBytes(id))}") }
                report("RECEIPT mode=$mode trial=$trial backgroundObjects=4000 historyCommits=$revisions " +
                    "elapsedNs=$elapsed cpuMs=$cpuMs listings=${listing.calls} rows=${listing.rows} listingNs=${listing.nanos} " +
                    "commitReads=${listing.commitReads} sealReads=${listing.sealReads} packReads=$packReads")
            }
            repeat(trials) { trial ->
                val order = if (trial % 2 == 0) listOf("flat", "indexed") else listOf("indexed", "flat")
                order.forEach { measure(it, trial) }
            }

            if (indexedHistory.size >= 3) {
                check(indexedHistory[indexedHistory.size / 2].file.delete())
                val reopened = ImmutableNoteStore(File(local, "missing-ancestor-receipt"))
                assertEquals(root.id, indexedReceive(reopened, ListingMetrics()).root.id)
            }

            // Publish from a separate store without invoking the reader or its provider.
            val peer = ImmutableNoteStore(File(local, "peer"))
            val peerBase = indexedReceive(peer, ListingMetrics())
            val external = peer.saveThumbnail(peerBase.root, "peer thumbnail".toByteArray())
            val externalReceipt = IndexedPublisher(peer, packs, commits, peerBase).publish(external)
            assertEquals(2, externalReceipt.pack.index.objects.size)
            val receiver = ImmutableNoteStore(File(local, "external-edits"))
            val externalHead = indexedReceive(receiver, ListingMetrics()).root
            assertEquals(external.id, externalHead.id)
            receiver.install(externalHead)
            val packFile = File(packs, externalReceipt.pack.name)
            packFile.writeBytes(packFile.readBytes() + byteArrayOf(0))
            assertThrows(IllegalStateException::class.java) { indexedReceive(receiver, ListingMetrics()) }
            check(packFile.delete())
            assertThrows(IOException::class.java) { indexedReceive(receiver, ListingMetrics()) }
            assertEquals(external.id, receiver.current(external.info.id)?.id)
            check(externalReceipt.file.delete())
            assertEquals(root.id, indexedReceive(receiver, ListingMetrics()).root.id)
        } finally {
            providerRoot.deleteRecursively()
            local.deleteRecursively()
        }
    }

    private fun seedBackgroundObjects(flat: File, packs: File) {
        val objects = (0 until 4000).map { index ->
            val payload = "background-object-$index".toByteArray()
            val digest = ContentHash.digest(payload)
            val suffix = "$digest-00000000-0000-0000-0000-000000000000"
            File(flat, "object-$suffix").writeBytes(payload)
            File(flat, "seal-$suffix").writeText(digest)
            "o-$digest" to payload
        }
        objects.chunked(PACK_OBJECT_LIMIT).forEach { writePack(packs, null, it.toMap()) }
    }

    private inner class IndexedPublisher(
        private val source: ImmutableNoteStore,
        private val packs: File,
        private val commits: File,
        base: IndexedHead? = null,
    ) {
        private val published = base?.let { source.closure(it.root).toMutableSet() } ?: mutableSetOf()
        private var previousPack = base?.pack?.name

        fun publish(root: ImmutableNoteStore.Root): WrittenReceipt {
            val delta = source.closure(root, published).filterNot { it in published }.associateWith(source::objectBytes)
            val pack = writePack(packs, previousPack, delta)
            val receipt = writeReceipt(commits, pack, source, root)
            published.addAll(delta.keys)
            previousPack = pack.name
            return WrittenReceipt(receipt, pack)
        }
    }

    private data class WrittenReceipt(val file: File, val pack: PackAddress)
    private data class PackIndex(val previous: String?, val objects: Set<String>)
    private data class PackAddress(val name: String, val index: PackIndex)
    private data class IndexedHead(val root: ImmutableNoteStore.Root, val pack: PackAddress)
    private data class OpenedPack(val index: PackIndex, val objects: Map<String, ByteArray>)

    private fun writePack(directory: File, previous: String?, objects: Map<String, ByteArray>): PackAddress {
        val index = PackIndex(previous, objects.keys)
        val indexBytes = encodeIndex(index)
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zip ->
            zip.setLevel(0)
            fun entry(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(bytes)
                zip.closeEntry()
            }
            entry(INDEX_ENTRY, indexBytes)
            objects.forEach { (id, bytes) -> entry(id, bytes) }
        }
        val bytes = buffer.toByteArray()
        val name = "pack-${ContentHash.digest(bytes)}-${ContentHash.digest(indexBytes)}.zip"
        val file = File(directory, name)
        if (!file.exists()) file.writeBytes(bytes)
        return PackAddress(name, index)
    }

    private fun writeReceipt(directory: File, pack: PackAddress, source: ImmutableNoteStore, root: ImmutableNoteStore.Root): File {
        val name = "commit-${root.info.id}-${root.id.removePrefix("o-")}-${UUID.randomUUID()}"
        val indexBytes = encodeIndex(pack.index)
        return File(directory, name).also { file ->
            DataOutputStream(file.outputStream()).use { output ->
                output.writeUTF(pack.name)
                output.writeInt(indexBytes.size)
                output.write(indexBytes)
                output.write(source.objectBytes(root.id))
            }
        }
    }

    private fun encodeIndex(index: PackIndex): ByteArray {
        check(index.objects.size in 1..PACK_OBJECT_LIMIT)
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeUTF(index.previous.orEmpty())
            output.writeInt(index.objects.size)
            index.objects.sorted().forEach(output::writeUTF)
        }
        return buffer.toByteArray()
    }

    private fun indexFor(name: String, bytes: ByteArray): PackIndex {
        check(packName.matches(name) && name.endsWith("-${ContentHash.digest(bytes)}.zip"))
        return DataInputStream(bytes.inputStream()).use { input ->
            val previous = input.readUTF().ifEmpty { null }
            val count = input.readInt()
            check(count in 1..PACK_OBJECT_LIMIT)
            val objects = List(count) { input.readUTF().also { check(it.matches(ImmutableNoteStore.OBJECT)) } }.toSet()
            check(objects.size == count && input.read() == -1)
            PackIndex(previous, objects)
        }
    }

    private fun openPack(packs: PackedFiles, name: String): OpenedPack {
        val bytes = packs.read(name)
        check(name.startsWith("pack-${ContentHash.digest(bytes)}-"))
        return ZipInputStream(bytes.inputStream()).use { zip ->
            check(zip.nextEntry?.name == INDEX_ENTRY)
            val index = indexFor(name, zip.readBytes())
            val objects = mutableMapOf<String, ByteArray>()
            while (true) {
                val entry = zip.nextEntry ?: break
                val content = zip.readBytes()
                check(entry.name == "o-${ContentHash.digest(content)}" && objects.put(entry.name, content) == null)
            }
            check(index.objects == objects.keys)
            OpenedPack(index, objects)
        }
    }

    private fun readIndexed(
        commits: PackedFiles,
        packs: PackedFiles,
        receiver: ImmutableNoteStore,
        listing: ListingMetrics,
    ): IndexedHead = receiver.batchObjectNames {
        val receipts = listing.names(commits).map { name ->
            val hash = "o-${name.substring(44, 108)}"
            listing.commitReads++
            DataInputStream(commits.openRead(name)).use { input ->
                val pack = input.readUTF()
                val count = input.readInt()
                check(count in 1..8192)
                val index = indexFor(pack, ByteArray(count).also(input::readFully))
                val rootBytes = input.readBytes()
                check(hash == "o-${ContentHash.digest(rootBytes)}")
                receiver.importObject(hash, rootBytes.inputStream())
                IndexedHead(receiver.root(hash), PackAddress(pack, index))
            }
        }
        val availablePacks = listing.names(packs)
        val advertisedPacks = receipts.associate { it.pack.name to it.pack.index }
        val verifiedPacks = mutableMapOf<String, OpenedPack>()
        fun fetchPack(name: String): OpenedPack = verifiedPacks.getOrPut(name) {
            listing.packReads++
            openPack(packs, name)
        }
        val visitedPacks = mutableSetOf<String>()
        val locations = mutableMapOf<String, String>()
        for (receipt in receipts) {
            var name: String? = receipt.pack.name
            while (name != null && visitedPacks.add(name)) {
                val current = name
                if (current !in availablePacks) throw IOException("Missing referenced pack: $current")
                val index = advertisedPacks[current] ?: fetchPack(current).index
                index.objects.forEach { locations.putIfAbsent(it, current) }
                name = index.previous
            }
        }
        val previousFetch = receiver.fetch
        receiver.fetch = { id -> fetchPack(locations.getValue(id)).objects.getValue(id).inputStream() }
        try {
            val ancestors = mutableSetOf<String>()
            val pending = java.util.ArrayDeque<String>()
            receipts.forEach { pending.addAll(it.root.parents) }
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                if (ancestors.add(id)) pending.addAll(receiver.root(id).parents)
            }
            val head = receipts.single { it.root.id !in ancestors }
            fetchPack(head.pack.name)
            check(receiver.closure(head.root).all { it in locations })
            receiver.verify(head.root, bodies = false)
            head
        } catch (error: Exception) {
            receiver.fetch = previousFetch
            throw error
        }
    }

    private class ListingMetrics {
        var calls = 0
        var rows = 0
        var nanos = 0L
        var commitReads = 0
        var sealReads = 0
        var packReads = 0

        fun names(files: PackedFiles): Set<String> {
            val start = SystemClock.elapsedRealtimeNanos()
            val names = files.names()
            nanos += SystemClock.elapsedRealtimeNanos() - start
            calls++
            rows += names.size
            return names
        }
    }

    private companion object {
        const val PACK_OBJECT_LIMIT = 64
        const val INDEX_ENTRY = "pack-index"
        val packName = Regex("pack-[a-f0-9]{64}-[a-f0-9]{64}\\.zip")
    }
}
