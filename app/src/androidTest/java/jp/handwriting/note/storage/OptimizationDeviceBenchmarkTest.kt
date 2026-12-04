package jp.handwriting.note.storage

import java.util.UUID
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import android.os.Bundle
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.test.platform.app.InstrumentationRegistry
import jp.handwriting.note.editor.EditorStroke
import jp.handwriting.note.editor.OrderedEdits
import jp.handwriting.note.editor.StrokeIndex
import jp.handwriting.note.editor.ViewPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Synthetic, local-only workloads. Timings are reported, never used as flaky pass/fail limits. */
class OptimizationDeviceBenchmarkTest {

    private inline fun measure(name: String, action: () -> Unit) {
        repeat(3) { action() }
        val samples = List(9) {
            val start = System.nanoTime()
            action()
            (System.nanoTime() - start) / 1_000_000.0
        }.sorted()
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("stream", "\nOPTIMIZATION $name medianMs=${samples[4]} samplesMs=$samples\n")
        })
    }

    @Test fun initialViewportDecode() = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureInitialNoteOpen") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = File(context.cacheDir, "initial-viewport-${UUID.randomUUID()}").also { check(it.mkdirs()) }
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val manifest = files.create("initial viewport benchmark")
            val brush = Brush.createWithColorIntArgb(StockBrushes.pressurePen(), 0xff202b33.toInt(), 3f, .03f)
            val entries = List(960) { i ->
                val firstScreen = i % 5 == 0
                val x = 5f + i % 8 * 14f
                val y = if (firstScreen) 15f + i % 90 else 220f + i % 1260
                val inputs = MutableStrokeInputBatch()
                repeat(32) { point ->
                    inputs.add(InputToolType.STYLUS, x + point, y + point % 7,
                        point * 4L, pressure = .25f + point % 9 * .07f)
                }
                OrderedEdits.Entry(i + 1L, EditorStroke(Stroke(brush, inputs)))
            }
            val refs = entries.map { StrokeRef(it.id, it.value.storageId) }
            NoteRepository(files).save(NoteSnapshot(manifest.copy(strokes = refs, nextId = refs.size + 1L), entries))
            val position = ViewPosition(zoom = 6f)
            val expected = refs.filterIndexed { i, _ -> i % 5 == 0 }
            measure("opening-previous-padded-viewport") {
                val source = checkNotNull(files.spatial(manifest.info.id))
                val result = source.load(0f, 1500f, emptySet()) { ref, bytes ->
                    NoteRepository.decodeStroke(ref.storageId, bytes).bounds
                    ref
                }
                assertEquals(refs, result)
            }
            measure("opening-visible-viewport") {
                val result = NoteRepository(files).loadVisible(manifest.info.id, 1f, position)
                assertEquals(expected, result.entries.map { StrokeRef(it.id, it.value.storageId) })
                assertTrue(result.partial)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun reopenDenseViewport() = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureRepeatNoteDecode") == "true")
        val trials = (args.getString("reopenTrials") ?: "3").toInt().also { require(it in 1..10) }
        val rename = args.getString("renameBeforeRepeatDecode") == "true"
        val shift = args.getString("shiftBeforeRepeatDecode") == "true"
        val edit = args.getString("editBeforeRepeatDecode") == "true"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "repeat-note-decode-").toFile()
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val base = saveDenseNote(files, "Repeat dense viewport")
            val refs = base.strokes
            repeat(trials) { trial ->
                val repository = NoteRepository(files)
                val firstStart = System.nanoTime()
                val first = repository.loadVisible(base.info.id, 1f)
                val firstMs = (System.nanoTime() - firstStart) / 1_000_000.0
                val title = "Renamed viewport $trial"
                if (rename) repository.rename(base.info.id, title)
                val currentRefs = if (edit) {
                    val original = first.entries.first()
                    val changed = OrderedEdits.Entry(original.id, original.value.translated(1f, 0f))
                    val ref = StrokeRef(changed.id, changed.value.storageId)
                    val info = if (rename) first.manifest.info.copy(title = title) else first.manifest.info
                    repository.save(NoteSnapshot(NoteManifest(info, listOf(ref), base.nextId),
                        listOf(changed), loadedIds = setOf(ref.id)))
                    listOf(ref) + refs.drop(1)
                } else refs
                val repeatStart = System.nanoTime()
                val position = if (shift) ViewPosition(top = 60f) else null
                val reopened = repository.loadVisible(base.info.id, 1f, position)
                val repeatMs = (System.nanoTime() - repeatStart) / 1_000_000.0
                if (rename) assertEquals(title, reopened.manifest.info.title)
                assertEquals(refs.map { it.id }, first.entries.map { it.id })
                val firstRefs = first.entries.map { StrokeRef(it.id, it.value.storageId) }
                if (edit) assertEquals(refs.drop(1), firstRefs.drop(1)) else assertEquals(refs, firstRefs)
                assertEquals(if (shift) currentRefs.drop(12) else currentRefs, reopened.entries.map { StrokeRef(it.id, it.value.storageId) })
                val earlier = first.entries.associateBy { it.id }
                val reused = reopened.entries.count { earlier[it.id]?.value === it.value }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "\nREOPEN_DECODE trial=$trial firstMs=$firstMs repeatMs=$repeatMs reused=$reused\n")
                })
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun decodeDenseNoteForExport() = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureExportDecode") == "true")
        val trials = (args.getString("exportDecodeTrials") ?: "3").toInt().also { require(it in 1..10) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "export-note-decode-").toFile()
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val note = saveDenseNote(files, "Dense export")
            repeat(trials) { trial ->
                for (parallel in listOf(trial % 2 != 0, trial % 2 == 0)) {
                    val repository = NoteRepository(files)
                    val start = System.nanoTime()
                    val loaded = if (parallel) repository.loadForExport(note.info.id) else repository.load(note.info.id)
                    val bounds = loaded.entries.map { checkNotNull(it.value.bounds) }
                    val elapsed = (System.nanoTime() - start) / 1_000_000.0
                    assertEquals(note.strokes, loaded.entries.map { StrokeRef(it.id, it.value.storageId) })
                    assertEquals(note.strokes.size, bounds.size)
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\nEXPORT_DECODE trial=$trial parallel=$parallel elapsedMs=$elapsed\n")
                    })
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun decodeDenseRegionAheadOfViewport() = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureNextRegionDecode") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "next-region-decode-").toFile()
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val note = saveDenseNote(files, "Dense region ahead")
            val repository = NoteRepository(files)
            assertTrue(repository.loadVisible(note.info.id, 1f, ViewPosition(top = 1000f)).entries.isEmpty())
            val source = checkNotNull(files.spatial(note.info.id))
            val top = 0f
            val bottom = 1000f
            val previous = setOf(1L)
            repeat(5) { trial ->
                for (parallel in listOf(trial % 2 != 0, trial % 2 == 0)) {
                    val start = System.nanoTime()
                    val entries = if (parallel) {
                        repository.loadNextRegion(note.info.id, top, bottom, previous) {}
                    } else {
                        source.nextRecords(top, bottom, previous).map { (ref, bytes) ->
                            OrderedEdits.Entry(ref.id, NoteRepository.decodeStroke(ref.storageId, bytes))
                        }
                    }
                    val bounds = entries.map { checkNotNull(it.value.bounds) }
                    val elapsed = (System.nanoTime() - start) / 1_000_000.0
                    assertEquals(note.strokes.drop(1), entries.map { StrokeRef(it.id, it.value.storageId) })
                    assertEquals(entries.size, bounds.size)
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\nNEXT_REGION trial=$trial parallel=$parallel elapsedMs=$elapsed\n")
                    })
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun previewAfterDistantEdits() = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("measurePreviewAfterDistantEdits") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "distant-preview-").toFile()
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val note = saveDenseNote(files, "Distant edit preview")
            val repository = NoteRepository(files)
            val id = note.info.id
            val original = checkNotNull(repository.previewBitmap(id))
            val brush = Brush.createWithColorIntArgb(StockBrushes.marker(), 0xff205e35.toInt(), 5f, .01f)
            try {
                repeat(5) { trial ->
                    val y = 2300f + trial * 50f
                    val inputs = MutableStrokeInputBatch().add(InputToolType.STYLUS, 40f, y, 0L, pressure = .4f)
                        .add(InputToolType.STYLUS, 90f, y, 60L, pressure = .5f)
                    val added = OrderedEdits.Entry(note.nextId + trial, EditorStroke(Stroke(brush, inputs)))
                    val edit = note.copy(strokes = listOf(StrokeRef(added.id, added.value.storageId)), nextId = added.id + 1L)
                    repository.save(NoteSnapshot(edit, listOf(added), loadedIds = setOf(added.id)))
                    val start = System.nanoTime()
                    val preview = checkNotNull(repository.previewBitmap(id))
                    val elapsed = (System.nanoTime() - start) / 1_000_000.0
                    try { assertTrue(original.sameAs(preview)) } finally { preview.recycle() }
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\nDISTANT_PREVIEW trial=$trial elapsedMs=$elapsed\n")
                    })
                }
            } finally {
                original.recycle()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun initialViewportWithUnevenStrokes() = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureUnevenViewport") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "uneven-viewport-").toFile()
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val uniformCounts = List(24) { 8000 }
            val unevenCounts = List(72) { if (it < 18) 8000 else 24 }
            val uniform = saveDenseNote(files, "Uniform strokes", uniformCounts)
            val uneven = saveDenseNote(files, "Uneven strokes", unevenCounts)
            repeat(5) { trial ->
                for (mixedLengths in listOf(trial % 2 != 0, trial % 2 == 0)) {
                    val (note, counts) = if (mixedLengths) uneven to unevenCounts else uniform to uniformCounts
                    val repository = NoteRepository(files)
                    val start = System.nanoTime()
                    val loaded = repository.loadVisible(note.info.id, 1f)
                    val elapsed = (System.nanoTime() - start) / 1_000_000.0
                    assertFalse(loaded.partial)
                    assertEquals(note.strokes, loaded.entries.map { StrokeRef(it.id, it.value.storageId) })
                    assertEquals(counts, loaded.entries.map { it.value.ink.inputs.size })
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\nUNEVEN_VIEW trial=$trial mixedLengths=$mixedLengths elapsedMs=$elapsed\n")
                    })
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun coldOpenDenseNoteByPackLayout() = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureDensePackOpen") == "true")
        val trials = (args.getString("densePackOpenTrials") ?: "5").toInt().also { require(it in 1..10) }
        val fetchDelayMs = (args.getString("densePackFetchDelayMs") ?: "0").toLong().also { require(it >= 0L) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "dense-pack-open-").toFile()
        data class Seed(val directory: File, val id: String, val packIds: Set<String>)
        try {
            val points = List(24) { 8000 }
            val bodySnapshots = File(directory, "body-snapshots")
            if (fetchDelayMs > 0) check(bodySnapshots.mkdir())
            val (refs, batched, incremental) = run {
                val entries = denseEntries(points)
                val refs = entries.map { StrokeRef(it.id, it.value.storageId) }
                fun seed(incremental: Boolean): Seed {
                    val path = File(directory, if (incremental) "incremental" else "batched")
                    val files = NoteFiles.open(path)
                    val note = files.create("Dense pack opening")
                    val repository = NoteRepository(files)
                    if (incremental) {
                        for ((index, entry) in entries.withIndex()) {
                            val ref = refs[index]
                            val edit = note.copy(strokes = listOf(ref), nextId = ref.id + 1)
                            repository.save(NoteSnapshot(edit, listOf(entry), loadedIds = setOf(ref.id)))
                        }
                    } else {
                        repository.save(NoteSnapshot(note.copy(strokes = refs, nextId = refs.last().id + 1), entries))
                    }
                    val store = files.format3.store
                    val root = checkNotNull(store.current(note.info.id))
                    val rows = root.pages.flatMap(store::rows).sortedBy { it.ref.id }
                    assertEquals(refs, rows.map { it.ref })
                    val packIds = rows.map { it.body.objectId }.toSet()
                    if (incremental) assertEquals(entries.size, packIds.size)
                    else assertTrue("Batched seed used ${packIds.size} packs", packIds.size in 1..2)
                    if (fetchDelayMs > 0) for (id in packIds) {
                        val snapshot = File(bodySnapshots, id)
                        if (!snapshot.exists()) File(store.directory, "objects/$id").copyTo(snapshot)
                        assertEquals(id.removePrefix("o-"), ContentHash.digest(snapshot))
                    }
                    return Seed(path, note.info.id, packIds)
                }
                Triple(refs, seed(incremental = false), seed(incremental = true))
            }

            fun readRecords(files: NoteFiles, id: String) = checkNotNull(files.spatial(id)).records(0f, 1000f, emptySet())
            val expected = readRecords(NoteFiles.open(batched.directory), batched.id)
            assertEquals(refs, expected.map { it.ref })
            val bodyHashes = expected.map { it.bodyHash }
            val modes = listOf("batched" to batched, "incremental" to incremental)
            val readSamples = modes.associate { (mode, _) -> mode to mutableListOf<Double>() }
            val openSamples = modes.associate { (mode, _) -> mode to mutableListOf<Double>() }
            fun openForMeasurement(seed: Seed, fetches: AtomicInteger): NoteFiles = NoteFiles.open(seed.directory).also { files ->
                if (fetchDelayMs == 0L) return@also
                val store = files.format3.store
                // Remove only the body packs produced by this fixture. Its head and index stay local.
                for (id in seed.packIds) {
                    val local = File(store.directory, "objects/$id")
                    check(!local.exists() || (local.isFile && local.delete())) { "Could not clear fixture body pack $id" }
                }
                store.fetch = { id ->
                    check(id in seed.packIds) { "Unexpected missing fixture object $id" }
                    fetches.incrementAndGet()
                    Thread.sleep(fetchDelayMs)
                    File(bodySnapshots, id).inputStream()
                }
            }
            repeat(trials) { trial ->
                val order = if (trial % 2 == 0) modes else modes.asReversed()
                for ((mode, seed) in order) {
                    // Fresh repository and store instances exclude decoded strokes and page indexes.
                    // The operating system's file cache is shared across the alternating trials.
                    val openFetches = AtomicInteger()
                    val repository = NoteRepository(openForMeasurement(seed, openFetches))
                    val openStart = System.nanoTime()
                    val loaded = repository.loadVisible(seed.id, 1f, ViewPosition())
                    val openMs = (System.nanoTime() - openStart) / 1_000_000.0
                    assertFalse(loaded.partial)
                    assertEquals(refs, loaded.entries.map { StrokeRef(it.id, it.value.storageId) })
                    assertEquals(bodyHashes, loaded.entries.map { it.value.verifiedBodyHash })
                    assertEquals(points, loaded.entries.map { it.value.ink.inputs.size })

                    val readFetches = AtomicInteger()
                    val files = openForMeasurement(seed, readFetches)
                    val readStart = System.nanoTime()
                    val records = readRecords(files, seed.id)
                    val readMs = (System.nanoTime() - readStart) / 1_000_000.0
                    assertEquals(refs, records.map { it.ref })
                    assertEquals(bodyHashes, records.map { it.bodyHash })
                    records.zip(expected).forEach { (actual, original) -> assertArrayEquals(original.bytes, actual.bytes) }
                    val expectedFetches = if (fetchDelayMs == 0L) 0 else seed.packIds.size
                    assertEquals(expectedFetches, openFetches.get())
                    assertEquals(expectedFetches, readFetches.get())
                    readSamples.getValue(mode).add(readMs)
                    openSamples.getValue(mode).add(openMs)
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\nDENSE_PACK_OPEN trial=$trial mode=$mode packs=${seed.packIds.size} " +
                            "fetchDelayMs=$fetchDelayMs readFetches=${readFetches.get()} openFetches=${openFetches.get()} " +
                            "readMs=$readMs totalMs=$openMs\n")
                    })
                }
            }
            fun median(sorted: List<Double>) = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
            for ((mode, seed) in modes) {
                val reads = readSamples.getValue(mode).sorted()
                val opens = openSamples.getValue(mode).sorted()
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "\nDENSE_PACK_OPEN mode=$mode packs=${seed.packIds.size} fetchDelayMs=$fetchDelayMs " +
                        "strokes=${refs.size} points=${points.sum()} " +
                        "medianReadMs=${median(reads)} medianTotalMs=${median(opens)} readMs=$reads totalMs=$opens\n")
                })
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun saveDenseNote(files: NoteFiles, title: String, pointCounts: List<Int> = List(24) { 8000 }): NoteManifest {
        val base = files.create(title)
        val entries = denseEntries(pointCounts)
        val refs = entries.map { StrokeRef(it.id, it.value.storageId) }
        return base.copy(strokes = refs, nextId = entries.size + 1L).also {
            NoteRepository(files).save(NoteSnapshot(it, entries))
        }
    }

    private fun denseEntries(pointCounts: List<Int>): List<OrderedEdits.Entry<EditorStroke>> {
        val brush = Brush.createWithColorIntArgb(StockBrushes.marker(), 0x99202b33.toInt(), 3f, .01f)
        return pointCounts.mapIndexed { index, count ->
            val x = 40f + index % 12 * 70
            val y = 40f + index / 12 * 40
            val inputs = MutableStrokeInputBatch()
            repeat(count) { point ->
                inputs.add(InputToolType.STYLUS, x + point * 50f / count,
                    y + kotlin.math.sin(point * .2f) * 12f, point * 8L, pressure = .3f + .4f * point / count)
            }
            OrderedEdits.Entry(index + 1L, EditorStroke(Stroke(brush, inputs)))
        }
    }

    @Test fun storedNoteReadAndManifestTraversal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        val directory = File(context.cacheDir, "optimization-${UUID.randomUUID()}").also { check(it.mkdirs()) }
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val empty = files.create("synthetic benchmark")
            val refs = (1L..4096L).map { StrokeRef(it, UUID.randomUUID().toString()) }
            val placements = refs.associate { it.storageId to StrokePlacement(0f, 0f, 20f) }
            val body = ByteArray(128) { it.toByte() }
            files.save(empty.copy(strokes = refs, nextId = 4097), placements) { body }
            val store = ImmutableNoteStore(File(directory, "store"))
            val root = store.importNote(files.document(empty.info.id))
            measure("visible-4096") {
                val result = store.visible(root, 0f, 100f, emptySet())
                assertEquals(refs, result.map { it.first })
                assertTrue(result.all { it.second.contentEquals(body) })
            }
            val selected = refs[2048]
            measure("shared-pack-one-of-4096") {
                val (ref, bytes) = store.read(root, listOf(selected)).single()
                assertEquals(selected, ref)
                assertTrue(bytes.contentEquals(body))
            }
            val expected = root.pages.flatMap { store.rows(it).map { row -> row.ref } }
            measure("manifest-4096") {
                val strokes = store.manifest(root).strokes
                assertEquals(expected, strokes.toList())
                assertEquals(expected.last(), strokes.last())
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun viewportQueries() {
        val index = StrokeIndex<Int>()
        repeat(100_000) { i ->
            val y = (i / 20) * 20f
            index.add(i.toLong(), i, StrokeIndex.Bounds((i % 20) * 30f, y, (i % 20) * 30f + 25f, y + 25f))
        }
        measure("viewport-100000-500queries") {
            repeat(500) { i ->
                val y = i * 100f
                val result = index.query(StrokeIndex.Bounds(0f, y, 1000f, y + 1000f))
                assertEquals(if (i == 0) 1020 else 1040, result.size)
                assertTrue(result.zipWithNext().all { (a, b) -> a.first < b.first })
            }
        }
    }
}
