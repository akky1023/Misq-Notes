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
            val indexedObjects = indexedHistory.sumOf { it.pack.index.entries.size }
            assertEquals(expectedClosure.size, indexedObjects)
            check(indexedHistory.drop(1).all { it.pack.index.entries.size == 2 })
            report("RECEIPT_SEND mode=indexed historyCommits=$revisions objects=$indexedObjects " +
                "files=${indexedUploads.size} bytes=${indexedUploads.sumOf(File::length)} " +
                "lastObjects=${indexedHistory.last().pack.index.entries.size} " +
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
            assertEquals(2, externalReceipt.pack.index.entries.size)
            val receiver = ImmutableNoteStore(File(local, "external-edits"))
            val externalHead = indexedReceive(receiver, ListingMetrics()).root
            assertEquals(external.id, externalHead.id)
            receiver.install(externalHead)
            val packFile = File(packs, externalReceipt.pack.name)
            packFile.writeBytes(packFile.readBytes() + byteArrayOf(0))
            assertThrows(IOException::class.java) { indexedReceive(receiver, ListingMetrics()) }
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
        private var previousPack = base?.pack?.address

        fun publish(root: ImmutableNoteStore.Root): WrittenReceipt {
            val delta = source.closure(root, published).filterNot { it in published }.associateWith(source::objectBytes)
            val pack = writePack(packs, previousPack, delta)
            val receipt = writeReceipt(commits, pack, source, root)
            published.addAll(delta.keys)
            previousPack = pack.address
            return WrittenReceipt(receipt, pack)
        }
    }

    private data class WrittenReceipt(val file: File, val pack: PackAddress)
    private data class PackAddress(val address: IndexedDeltaPack.Address, val index: IndexedDeltaPack.Index) {
        val name get() = packFileName(address)
    }
    private data class IndexedHead(val root: ImmutableNoteStore.Root, val pack: PackAddress)
    private data class OpenedPack(val index: IndexedDeltaPack.Index, val objects: Map<String, ByteArray>)

    private fun writePack(directory: File, previous: IndexedDeltaPack.Address?, objects: Map<String, ByteArray>): PackAddress {
        val index = IndexedDeltaPack.Index(previous, objects.map { (id, bytes) -> IndexedDeltaPack.Entry(id, bytes.size) })
        val staging = File.createTempFile("pack-", ".tmp", directory)
        try {
            val pack = staging.outputStream().buffered().use { output ->
                IndexedDeltaPack.write(output, index, open = { objects.getValue(it.id).inputStream() })
            }
            val target = File(directory, packFileName(pack.address))
            if (!target.exists()) check(staging.renameTo(target))
            return PackAddress(pack.address, pack.index)
        } finally {
            staging.delete()
        }
    }

    private fun writeReceipt(directory: File, pack: PackAddress, source: ImmutableNoteStore, root: ImmutableNoteStore.Root): File {
        val name = "commit-${root.info.id}-${root.id.removePrefix("o-")}-${UUID.randomUUID()}"
        return File(directory, name).also { file ->
            DataOutputStream(file.outputStream()).use { output ->
                output.writeUTF(pack.name)
                check(IndexedDeltaPack.writeIndex(output, pack.index) == pack.address.indexDigest)
                output.write(source.objectBytes(root.id))
            }
        }
    }

    private fun openPack(packs: PackedFiles, name: String): OpenedPack {
        val address = parsePackFileName(name)
        val staging = mutableMapOf<String, ByteArrayOutputStream>()
        val index = packs.openRead(name).buffered().use { input ->
            IndexedDeltaPack.read(input, address, stagingOutput = { entry ->
                ByteArrayOutputStream(entry.size).also { staging[entry.id] = it }
            })
        }
        return OpenedPack(index, staging.mapValues { it.value.toByteArray() })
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
                val address = parsePackFileName(pack)
                val index = IndexedDeltaPack.readIndex(input, address.indexDigest)
                val rootBytes = input.readBytes()
                IndexedHead(checkNotNull(receiver.importCommit(hash, rootBytes)), PackAddress(address, index))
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
                index.entries.forEach { locations.putIfAbsent(it.id, current) }
                name = index.previous?.let(::packFileName)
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
        val packName = Regex("pack-([a-f0-9]{64})-([a-f0-9]{64})\\.bin")
        fun packFileName(address: IndexedDeltaPack.Address) = "pack-${address.digest}-${address.indexDigest}.bin"
        fun parsePackFileName(name: String): IndexedDeltaPack.Address {
            val match = checkNotNull(packName.matchEntire(name))
            return IndexedDeltaPack.Address(match.groupValues[1], match.groupValues[2])
        }
    }
}
