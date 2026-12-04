package jp.handwriting.note.storage

import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assume.assumeTrue
import org.junit.Test

class ExternalSyncBenchmarkTest {
    @Test fun unchangedPublishAndReceiveReadsAdvertisements() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureCombinedSync") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val name = "combined-sync-${UUID.randomUUID()}"
        val directory = File(context.cacheDir, "working-set-provider/$name")
        val remote = File(directory, "misq-v3").also { check(it.mkdirs()) }
        File(remote, ".virtual-object-count").writeText("4000")
        val local = File(context.cacheDir, "combined-store-$name")
        try {
            val tree = android.provider.DocumentsContract.buildTreeDocumentUri(
                "net.neomenia.misqnotes.probe.tests.working-set", name)
            val files = PackedDocumentFiles(context.contentResolver, tree, "misq-v3")
            val listings = TimedCalls("listing")
            val advertisements = TimedCalls("advertisement")
            val counted = object : PackedFiles by files {
                override fun names(): Set<String> = listings.measure(files::names)
                override fun read(name: String): ByteArray = if (name.startsWith("commit-")) {
                    advertisements.measure { files.read(name) }
                } else files.read(name)
                override fun openRead(name: String): InputStream = if (name.startsWith("commit-")) {
                    advertisements.measureStream { files.openRead(name) }
                } else files.openRead(name)
            }
            val store = ImmutableNoteStore(local)
            val transport = ImmutableNoteTransport(store, counted)
            val roots = List(128) { store.create(NoteInfo(UUID.randomUUID().toString(), "Note $it", 0, 0)) }
            transport.publishAll(roots)
            repeat(5) { trial ->
                val oldListing = listings.snapshot()
                val oldAdvertisements = advertisements.snapshot()
                val start = System.nanoTime()
                transport.withInventorySnapshot {
                    roots.forEach { transport.publish(it) }
                    roots.forEach { check(transport.heads(it.info.id).single().id == it.id) }
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000.0
                val listing = (listings.snapshot().nanos - oldListing.nanos) / 1_000_000.0
                val reads = advertisements.snapshot().calls - oldAdvertisements.calls
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "\nCOMBINED_SYNC trial=$trial notes=${roots.size} totalMs=$elapsed listingMs=$listing advertisementReads=$reads\n")
                })
            }
        } finally {
            directory.deleteRecursively()
            local.deleteRecursively()
        }
    }

    @Test fun discoverAppendInLargeInventory() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureInventoryAppend") == "true")
        val count = (args.getString("backgroundObjects") ?: "75000").toInt().also { require(it in 1..75000) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val name = "append-inventory-${UUID.randomUUID()}"
        val directory = File(context.cacheDir, "working-set-provider/$name")
        val remote = File(directory, "misq-v3").also { check(it.mkdirs()) }
        File(remote, ".virtual-object-count").writeText(count.toString())
        val local = File(context.cacheDir, "append-store-$name")
        try {
            val tree = android.provider.DocumentsContract.buildTreeDocumentUri(
                "net.neomenia.misqnotes.probe.tests.working-set", name)
            val files = PackedDocumentFiles(context.contentResolver, tree, "misq-v3")
            val listings = TimedCalls("listing")
            val counted = object : PackedFiles by files {
                override fun names(): Set<String> = listings.measure(files::names)
            }
            val source = ImmutableNoteStore(local)
            val publisher = ImmutableNoteTransport(source, PackedDocumentFiles(context.contentResolver, tree, "misq-v3"))
            val receiver = ImmutableNoteTransport(ImmutableNoteStore(File(local, "receiver")), counted)
            val notes = mutableSetOf<String>()
            check(receiver.withInventorySnapshot { receiver.noteIds() }.isEmpty())
            publisher.withInventorySnapshot {
                repeat(5) { trial ->
                    val root = source.create(NoteInfo(UUID.randomUUID().toString(), "New notebook $trial", 0, 0))
                    publisher.publish(root)
                    notes.add(root.info.id)
                    val previous = listings.snapshot()
                    val start = System.nanoTime()
                    receiver.withInventorySnapshot {
                        check(receiver.noteIds() == notes)
                        val elapsed = System.nanoTime() - start
                        val listing = listings.snapshot().nanos - previous.nanos
                        check(receiver.heads(root.info.id).single().id == root.id)
                        instrumentation.sendStatus(0, Bundle().apply {
                            putString("stream", "\nINVENTORY_APPEND trial=$trial files=${count * 2} totalMs=${elapsed / 1_000_000.0} " +
                                "listingMs=${listing / 1_000_000.0} indexMs=${(elapsed - listing) / 1_000_000.0}\n")
                        })
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
            local.deleteRecursively()
        }
    }

    /** Reproduces the production listing path without touching selected folders or creating 150k files. */
    @Test fun repeatedLargeInventoryWithSmallNote() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureLargeInventory") == "true")
        val count = (args.getString("backgroundObjects") ?: "75000").toInt().also { require(it in 0..150000) }
        val seconds = (args.getString("durationSeconds") ?: "0").toLong().also { require(it in 0..86400) }
        val idleSeconds = (args.getString("idleSeconds") ?: "0").toLong().also { require(it in 0..3600) }
        val publicationMode = (args.getString("publicationMode") ?: "full").also { require(it in setOf("full", "direct")) }
        val rounds = (args.getString("inventoryRounds") ?: if (seconds > 0) "10000" else "6")
            .toInt().also { require(it in 1..10000) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val name = "inventory-${UUID.randomUUID()}"
        val directory = File(context.cacheDir, "working-set-provider/$name")
        val remote = File(directory, "misq-v3").also { check(it.mkdirs()) }
        File(remote, ".virtual-object-count").writeText(count.toString())
        val local = File(context.cacheDir, "inventory-store-$name")
        try {
            val tree = android.provider.DocumentsContract.buildTreeDocumentUri(
                "net.neomenia.misqnotes.probe.tests.working-set", name)
            val files = PackedDocumentFiles(context.contentResolver, tree, "misq-v3", uniqueSiblingNames = true)
            var listings = 0
            var lookups = 0
            val packed = object : PackedFiles by files {
                override fun names(): Set<String> = files.names().also { listings++ }
                override fun isStillListed(name: String): Boolean = files.isStillListed(name).also { lookups++ }
            }
            val store = ImmutableNoteStore(local)
            val transport = ImmutableNoteTransport(store, packed)
            var root = store.create(NoteInfo(UUID.randomUUID().toString(), "Small note, large remote history", 0, 0))
            val deadline = SystemClock.elapsedRealtime() + seconds * 1000
            for (pass in 0 until rounds) {
                if (pass > 0 && seconds > 0 && SystemClock.elapsedRealtime() >= deadline) break
                val start = SystemClock.elapsedRealtime()
                val cpu = Process.getElapsedCpuTime()
                val before = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
                val previousListings = listings
                val previousLookups = lookups
                root = store.saveThumbnail(root, byteArrayOf(pass.toByte()))
                if (publicationMode == "direct") transport.publishAll(listOf(root))
                else transport.withInventorySnapshot { transport.publish(root) }
                if (publicationMode == "direct" && pass in 1..5) {
                    check(listings == previousListings && lookups > previousLookups) { "Expected warm SAF lookups" }
                }
                val after = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
                instrumentation.sendStatus(0, Bundle().apply { putString("stream",
                    "\nINVENTORY mode=$publicationMode pass=$pass backgroundFiles=${count * 2} listings=${listings - previousListings} lookups=${lookups - previousLookups} elapsedMs=${SystemClock.elapsedRealtime() - start} cpuMs=${Process.getElapsedCpuTime() - cpu} javaBefore=$before javaAfter=$after max=${Runtime.getRuntime().maxMemory()}\n") })
                if (idleSeconds > 0) SystemClock.sleep(minOf(idleSeconds * 1000,
                    if (seconds > 0) (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) else Long.MAX_VALUE))
            }
            val receiver = ImmutableNoteStore(File(local, "receiver"))
            val download = ImmutableNoteTransport(receiver, packed)
            val reopened = download.withInventorySnapshot { download.heads(root.info.id).single() }
            check(reopened.id == root.id)
            receiver.install(reopened)
            download.verifyRemote(reopened)
        } finally { directory.deleteRecursively(); local.deleteRecursively() }
    }

    @Test fun compareFreshAndReusedInventory() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureExternalSync") == "true")
        val revisions = (args.getString("historyCommits") ?: "20").toInt().also { require(it in 1..1000) }
        val trials = (args.getString("syncTrials") ?: "1").toInt().also { require(it in 1..10) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = UUID.randomUUID().toString()
        val directory = File(context.cacheDir, "working-set-provider/$name")
        val remote = File(directory, "misq-v3")
        check(remote.mkdirs())
        val local = File(context.cacheDir, "battery-sync-$name")
        try {
            val count = 4000
            repeat(count) { index ->
                val hash = index.toString(16).padStart(64, '0')
                val suffix = "$hash-00000000-0000-0000-0000-000000000000"
                check(File(remote, "object-$suffix").createNewFile())
                File(remote, "seal-$suffix").writeText(hash)
            }
            val tree = android.provider.DocumentsContract.buildTreeDocumentUri(
                "net.neomenia.misqnotes.probe.tests.working-set", name)
            val packed = PackedDocumentFiles(context.contentResolver, tree, "misq-v3")
            val listings = TimedCalls("listing")
            val commits = TimedCalls("commit")
            val seals = TimedCalls("seal")
            val opens = TimedCalls("objectOpen")
            val directorySyncs = TimedCalls("directorySync")
            val timings = listOf(listings, commits, seals, opens, directorySyncs)
            val counted = object : PackedFiles by packed {
                override fun names(): Set<String> = listings.measure(packed::names)
                override fun read(name: String): ByteArray = when {
                    name.startsWith("commit-") -> commits.measure { packed.read(name) }
                    name.startsWith("seal-") -> seals.measure { packed.read(name) }
                    else -> packed.read(name)
                }
                override fun openRead(name: String): InputStream = when {
                    name.startsWith("commit-") -> commits.measureStream { packed.openRead(name) }
                    name.startsWith("seal-") -> seals.measureStream { packed.openRead(name) }
                    else -> opens.measure { packed.openRead(name) }
                }
            }
            val transport = ImmutableNoteTransport(ImmutableNoteStore(local), counted)
            fun measure(label: String, trial: Int = 0, block: () -> Unit) {
                val wall = SystemClock.elapsedRealtime()
                val cpu = Process.getElapsedCpuTime()
                val before = timings.map(TimedCalls::snapshot)
                block()
                val elapsed = SystemClock.elapsedRealtime() - wall
                val cpuMs = Process.getElapsedCpuTime() - cpu
                val io = timings.zip(before).joinToString(" ") { (metric, previous) -> metric.since(previous) }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "\nSYNC $label files=${count * 2} historyCommits=$revisions trial=$trial elapsedMs=$elapsed cpuMs=$cpuMs $io\n")
                })
            }
            measure("listing") { check(counted.names().size == count * 2) }
            measure("cold") { transport.withInventorySnapshot { check(transport.noteIds().isEmpty()) } }
            measure("warm") { transport.withInventorySnapshot { check(transport.noteIds().isEmpty()) } }

            val source = ImmutableNoteStore(local)
            var root = source.create(NoteInfo(UUID.randomUUID().toString(), "Sync benchmark", 0, 0))
            val publisher = ImmutableNoteTransport(source, packed)
            publisher.withInventorySnapshot {
                repeat(revisions) {
                    root = source.saveThumbnail(root, byteArrayOf(it.toByte()))
                    publisher.publish(root)
                }
            }
            repeat(trials) { trial ->
                val receiverStore = ImmutableNoteStore(File(local, "receiver-$trial"), null) { path ->
                    directorySyncs.measure { syncNoteDirectory(path) }
                }
                val receiver = ImmutableNoteTransport(receiverStore, counted)
                repeat(2) { pass ->
                    val temperature = if (pass == 0) "cold" else "warm"
                    measure("$temperature-inventory", trial) {
                        receiver.withInventorySnapshot {
                            measure("$temperature-history", trial) {
                                check(receiver.heads(root.info.id).single().id == root.id)
                            }
                        }
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
            local.deleteRecursively()
        }
    }

    /** Work time is summed across readers and can exceed elapsed time when reads overlap. */
    private class TimedCalls(private val label: String) {
        private val calls = AtomicLong()
        private val nanos = AtomicLong()

        fun <T> measure(block: () -> T): T {
            val start = System.nanoTime()
            try {
                return block()
            } finally {
                record(start)
            }
        }

        fun measureStream(open: () -> InputStream): InputStream {
            val start = System.nanoTime()
            val stream = try {
                open()
            } catch (error: Exception) {
                record(start)
                throw error
            }
            return object : FilterInputStream(stream) {
                private var closed = false
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        super.close()
                    } finally {
                        record(start)
                    }
                }
            }
        }

        private fun record(start: Long) {
            nanos.addAndGet(System.nanoTime() - start)
            calls.incrementAndGet()
        }

        data class Sample(val calls: Long, val nanos: Long)

        fun snapshot() = Sample(calls.get(), nanos.get())

        fun since(before: Sample): String =
            "${label}Calls=${calls.get() - before.calls} ${label}WorkMs=${(nanos.get() - before.nanos) / 1_000_000}"
    }
}
