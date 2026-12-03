package jp.handwriting.note.storage

import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import jp.handwriting.note.editor.EditorStroke
import jp.handwriting.note.editor.OrderedEdits
import org.junit.Assume.assumeTrue
import org.junit.Test

class LocalSaveBenchmarkTest {
    @Test fun saveWhileDensePreviewRenders() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureSaveDuringPreview") == "true")
        val expectOverlap = args.getString("expectPreviewOverlap") == "true"
        val trials = (args.getString("previewTrials") ?: "3").toInt().also { require(it in 1..10) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation.targetContext.packageName == "net.neomenia.misqnotes.probe")
        val directory = kotlin.io.path.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(), "preview-save-").toFile()
        val brush = Brush.createWithColorIntArgb(StockBrushes.marker(), 0x99202b33.toInt(), 3f, .01f)
        fun entry(id: Long, x: Float, y: Float, points: Int): OrderedEdits.Entry<EditorStroke> {
            val inputs = MutableStrokeInputBatch()
            repeat(points) { point ->
                inputs.add(InputToolType.STYLUS, x + point * 50f / points,
                    y + kotlin.math.sin(point * .2f) * 12, point * 8L, pressure = .3f + .4f * point / points)
            }
            return OrderedEdits.Entry(id, EditorStroke(Stroke(brush, inputs)))
        }
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val entries = List(24) { index -> entry(index + 1L, 40f + index % 12 * 70, 40f + index / 12 * 40, 8_000) }
            fun save(repo: NoteRepository, base: NoteManifest, edited: List<OrderedEdits.Entry<EditorStroke>>, nextId: Long) {
                val refs = edited.map { StrokeRef(it.id, it.value.storageId) }
                repo.save(NoteSnapshot(base.copy(strokes = refs, nextId = nextId), edited, loadedIds = emptySet()))
            }
            repeat(trials) { trial ->
                val repo = NoteRepository(files)
                val base = files.create("Dense preview $trial")
                save(repo, base, entries, 25)
                val previewStarted = CountDownLatch(1)
                val preview = FutureTask {
                    previewStarted.countDown()
                    repo.preview(base.info.id)
                }
                val background = Thread(preview, "dense-preview-benchmark").also(Thread::start)
                try {
                    check(previewStarted.await(5, TimeUnit.SECONDS))
                    val deadline = SystemClock.elapsedRealtime() + 15_000
                    while (!background.stackTrace.let { stack ->
                        stack.any { it.className == NoteRepository::class.java.name &&
                            it.methodName in listOf("thumbnail", "renderThumbnail") } &&
                            stack.any { it.className.startsWith("net.neomenia.misqnotes.drawing.InkStrokeRenderer") }
                    }) {
                        check(!preview.isDone && SystemClock.elapsedRealtime() < deadline) { "Did not observe the preview draw" }
                        SystemClock.sleep(2)
                    }
                    val appended = listOf(entry(25L, 30f, 30f, 4))
                    val start = SystemClock.elapsedRealtimeNanos()
                    save(repo, base, appended, 26)
                    val saveMs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
                    val previewStillRunning = !preview.isDone
                    preview.get(15, TimeUnit.SECONDS)
                    check(files.format3.store.current(base.info.id)?.count == 25)
                    check(!files.thumbnailIsCurrent(base.info.id))
                    if (expectOverlap) {
                        check(previewStillRunning) { "Saving waited for the preview" }
                        check(!files.thumbnail(base.info.id).exists()) { "An obsolete preview was published" }
                    }
                    if (trial == trials - 1) {
                        val latestPreview = repo.preview(base.info.id)
                        check(latestPreview.isFile && files.thumbnailIsCurrent(base.info.id))
                        check(files.format3.store.current(base.info.id)?.count == 25)
                    }
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\nPREVIEW_SAVE trial=$trial saveMs=$saveMs previewStillRunning=$previewStillRunning\n")
                    })
                } finally {
                    preview.cancel(true)
                    background.join(15_000)
                    check(!background.isAlive)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun appendInSeparateSaves() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureLocalSave") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.cacheDir, "save-benchmark-${UUID.randomUUID()}")
        try {
            val store = ImmutableNoteStore(directory)
            val library = Format3Library(store, File(directory, "notes"))
            var note = library.create("Save benchmark", NotePaper(), 1)
            val placement = StrokePlacement(100f, 100f, 110f)
            val encoded = ByteArray(1024) { it.toByte() }
            fun append(first: Long, count: Int) {
                val strokes = List(count) { index -> StrokeRef(first + index, UUID.randomUUID().toString()) }
                library.save(note.copy(info = note.info.copy(updatedAt = first), strokes = strokes,
                    nextId = first + count), strokes.associate { it.storageId to placement }, emptySet()) { encoded }
            }
            append(1, 3600)
            val objects = File(directory, "objects")
            val before = store.objectNames()
            val cpu = Process.getElapsedCpuTime()
            val start = SystemClock.elapsedRealtimeNanos()
            repeat(45) { append(3601L + it, 1) }
            val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
            val cpuMillis = Process.getElapsedCpuTime() - cpu
            val added = store.objectNames() - before
            val bytes = added.sumOf { File(objects, it).length() }
            val root = checkNotNull(ImmutableNoteStore(directory).current(note.info.id))
            check(root.count == 3645)
            store.verify(root)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nSAVE batches=45 newObjects=${added.size} objectBytes=$bytes elapsedMs=$elapsed cpuMs=$cpuMillis\n")
            })
        } finally {
            directory.deleteRecursively()
        }
    }
}
