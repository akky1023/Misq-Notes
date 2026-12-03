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
        try {
            seedBackgroundObjects(flat, packs)
            val source = ImmutableNoteStore(File(local, "source"))
            var root = source.create(NoteInfo(UUID.randomUUID().toString(), "Receipt benchmark", 0, 0))
            val history = List(20) { revision ->
                source.saveThumbnail(root, byteArrayOf(revision.toByte())).also { root = it }
            }
            val flatPublisher = ImmutableNoteTransport(source, files("flat"))
            flatPublisher.withInventorySnapshot { history.forEach { flatPublisher.publish(it) } }
            val activePack = writePack(packs, source.closure(root).associateWith(source::objectBytes))
            history.forEach { writeReceipt(commits, activePack, source, it) }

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
                    }
                    val transport = ImmutableNoteTransport(receiver, counted)
                    transport.withInventorySnapshot { transport.heads(root.info.id).single() }
                } else indexedReceive(receiver, listing)
                val elapsed = SystemClock.elapsedRealtimeNanos() - start
                val cpuMs = Process.getElapsedCpuTime() - cpu
                assertEquals(root.id, received.id)
                val closure = receiver.closure(received)
                assertEquals(source.closure(root), closure)
                closure.forEach { id -> assertEquals(id, "o-${ContentHash.digest(receiver.objectBytes(id))}") }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "\nRECEIPT mode=$mode trial=$trial backgroundObjects=4000 historyCommits=${history.size} " +
                        "elapsedNs=$elapsed cpuMs=$cpuMs listings=${listing.calls} rows=${listing.rows} listingNs=${listing.nanos}\n")
                })
            }
            repeat(trials) { trial ->
                val order = if (trial % 2 == 0) listOf("flat", "indexed") else listOf("indexed", "flat")
                order.forEach { measure(it, trial) }
            }

            // Simulate another writer touching the folder without invoking the reader or its provider.
            val external = source.saveThumbnail(root, byteArrayOf(100))
            val externalPack = writePack(packs, source.closure(external).associateWith(source::objectBytes))
            val externalReceipt = writeReceipt(commits, externalPack, source, external)
            val receiver = ImmutableNoteStore(File(local, "external-edits"))
            val externalHead = indexedReceive(receiver, ListingMetrics())
            assertEquals(external.id, externalHead.id)
            receiver.install(externalHead)
            val packFile = File(packs, externalPack)
            packFile.writeBytes(packFile.readBytes() + byteArrayOf(0))
            assertThrows(IllegalStateException::class.java) { indexedReceive(receiver, ListingMetrics()) }
            check(packFile.delete())
            assertThrows(IOException::class.java) { indexedReceive(receiver, ListingMetrics()) }
            assertEquals(external.id, receiver.current(external.info.id)?.id)
            check(externalReceipt.delete())
            assertEquals(root.id, indexedReceive(receiver, ListingMetrics()).id)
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
        objects.chunked(64).forEach { writePack(packs, it.toMap()) }
    }

    private fun writePack(directory: File, objects: Map<String, ByteArray>): String {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zip ->
            zip.setLevel(0)
            objects.forEach { (id, bytes) ->
                zip.putNextEntry(ZipEntry(id).apply { time = 0 })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val bytes = buffer.toByteArray()
        val name = "pack-${ContentHash.digest(bytes)}.zip"
        val file = File(directory, name)
        if (!file.exists()) file.writeBytes(bytes)
        return name
    }

    private fun writeReceipt(directory: File, pack: String, source: ImmutableNoteStore, root: ImmutableNoteStore.Root): File {
        val name = "commit-${root.info.id}-${root.id.removePrefix("o-")}-${UUID.randomUUID()}"
        return File(directory, name).also { file ->
            DataOutputStream(file.outputStream()).use { output ->
                output.writeUTF(pack)
                output.write(source.objectBytes(root.id))
            }
        }
    }

    private fun readIndexed(
        commits: PackedFiles,
        packs: PackedFiles,
        receiver: ImmutableNoteStore,
        listing: ListingMetrics,
    ): ImmutableNoteStore.Root = receiver.batchObjectNames {
        val receipts = listing.names(commits).map { name ->
            val hash = "o-${name.substring(44, 108)}"
            val (pack, bytes) = DataInputStream(commits.openRead(name)).use { input -> input.readUTF() to input.readBytes() }
            receiver.importObject(hash, bytes.inputStream())
            receiver.root(hash) to pack
        }
        val ancestorIds = receipts.flatMap { (root, _) -> root.parents }.toSet()
        val (head, neededPack) = receipts.single { (root, _) -> root.id !in ancestorIds }
        if (neededPack !in listing.names(packs)) throw IOException("Missing referenced pack: $neededPack")
        val bytes = packs.read(neededPack)
        check(neededPack == "pack-${ContentHash.digest(bytes)}.zip")
        val objects = mutableMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val content = zip.readBytes()
                check(entry.name == "o-${ContentHash.digest(content)}" && objects.put(entry.name, content) == null)
                zip.closeEntry()
            }
        }
        receiver.fetch = { id -> objects.getValue(id).inputStream() }
        check(receiver.closure(head).all { it in objects })
        receiver.verify(head, bodies = false)
        head
    }

    private class ListingMetrics {
        var calls = 0
        var rows = 0
        var nanos = 0L

        fun names(files: PackedFiles): Set<String> {
            val start = SystemClock.elapsedRealtimeNanos()
            val names = files.names()
            nanos += SystemClock.elapsedRealtimeNanos() - start
            calls++
            rows += names.size
            return names
        }
    }
}
