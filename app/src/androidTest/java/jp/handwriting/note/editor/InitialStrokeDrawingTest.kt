package jp.handwriting.note.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import jp.handwriting.note.AppMessages
import jp.handwriting.note.PerformanceActivity
import jp.handwriting.note.storage.NoteFiles
import jp.handwriting.note.storage.NoteRepository
import jp.handwriting.note.storage.NoteSnapshot
import jp.handwriting.note.storage.StrokeRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.neomenia.misqnotes.drawing.InkStrokeRenderer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class InitialStrokeDrawingTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val handler = Handler(Looper.getMainLooper())

    @Test fun recordedPathsMatchHardwarePixelsWithOverlapAndFarCoordinates() {
        val strokes = listOf(
            1L to EditorStroke(stroke(25f, 200050f, 144, 0x99284466.toInt())),
            2L to EditorStroke(stroke(40f, 200055f, 144, 0x99774122.toInt())),
            3L to EditorStroke(stroke(80f, 200057f, 144, 0xdd224466.toInt())),
            4L to EditorStroke(stroke(71f, 200052f, 144, 0x9933a744.toInt())),
        )
        val transform = Matrix().apply { setTranslate(0f, -200000f) }
        val initial = runBlocking { InitialStrokeDrawing.record(strokes, 256, 256, transform) }
        val pictures = initial.pictures
        val parallelPictures = runBlocking { InitialStrokeDrawing.record(strokes, 256, 256, transform, workerLimit = 4).pictures }
        var publishedPrefix: android.graphics.Picture? = null
        val progressivePictures = runBlocking {
            InitialStrokeDrawing.record(strokes, 256, 256, transform, onPrefix = { publishedPrefix = it }).pictures
        }
        val prefix = checkNotNull(publishedPrefix)
        assertEquals(2, pictures.size)
        assertEquals(4, parallelPictures.size)
        assertSame(prefix, progressivePictures.first())
        val old = strokes.last().second
        val replacement = Stroke(old.ink.brush, old.ink.inputs)
        val resized = strokes.dropLast(1) + (strokes.last().first to EditorStroke(replacement, old.storageId))
        val resizedTransform = Matrix().apply { setTranslate(7f, -199996f) }
        val resizedCold = runBlocking { InitialStrokeDrawing.record(resized, 280, 282, resizedTransform) }
        val resizedWarm = runBlocking {
            InitialStrokeDrawing.record(resized, 280, 282, resizedTransform, previousGeometry = initial.geometry)
        }
        val unchanged = strokes.first().second.ink
        assertSame(initial.geometry.getValue(unchanged), resizedWarm.geometry.getValue(unchanged))
        assertNotSame(initial.geometry.getValue(old.ink), resizedWarm.geometry.getValue(replacement))
        assertFalse(resizedWarm.geometry.containsKey(old.ink))
        ActivityScenario.launch(PerformanceActivity::class.java).use { scenario ->
            lateinit var view: View
            var recorded = emptyList<android.graphics.Picture>()
            var vectorCount = strokes.size
            scenario.onActivity { activity ->
                activity.setShowWhenLocked(true); activity.setTurnScreenOn(true)
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val renderer = InkStrokeRenderer.createForDisplay()
                view = object : View(activity) {
                    override fun onDraw(canvas: Canvas) {
                        assertTrue(canvas.isHardwareAccelerated)
                        canvas.drawColor(Color.WHITE)
                        if (recorded.isNotEmpty()) InitialStrokeDrawing.draw(canvas, recorded)
                        else {
                            canvas.concat(transform)
                            repeat(vectorCount) { renderer.draw(canvas, strokes[it].second.ink, transform) }
                        }
                    }
                }
                val root = FrameLayout(activity)
                root.addView(view, FrameLayout.LayoutParams(256, 256))
                activity.setContentView(root)
            }
            fun capture(pictures: List<android.graphics.Picture>, count: Int = strokes.size): Bitmap {
                val committed = CountDownLatch(1)
                scenario.onActivity {
                    recorded = pictures
                    vectorCount = count
                    view.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
                    view.invalidate()
                }
                assertTrue("Hardware frame was never submitted", committed.await(10, TimeUnit.SECONDS))
                val output = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                val copied = CountDownLatch(1)
                var status = -1
                scenario.onActivity { activity ->
                    val location = IntArray(2).also(view::getLocationInWindow)
                    val rect = Rect(location[0], location[1], location[0] + 256, location[1] + 256)
                    PixelCopy.request(activity.window, rect, output, { status = it; copied.countDown() }, handler)
                }
                assertTrue(copied.await(10, TimeUnit.SECONDS)); assertEquals(PixelCopy.SUCCESS, status)
                return output
            }
            val reference = capture(emptyList())
            try {
                assertTrue((25 until 160).any { x -> (37 until 71).any { y -> reference.getPixel(x, y) != Color.WHITE } })
                for (drawing in listOf(pictures, parallelPictures, progressivePictures)) {
                    val result = capture(drawing)
                    try { assertTrue("Recorded strokes changed the initial GPU pixels", reference.sameAs(result)) }
                    finally { result.recycle() }
                }
            } finally { reference.recycle() }
            val firstStroke = capture(emptyList(), count = 1)
            try {
                val partial = capture(listOf(prefix))
                try { assertTrue("The partial frame must contain the first stroke only", firstStroke.sameAs(partial)) }
                finally { partial.recycle() }
            } finally { firstStroke.recycle() }
            val resizedReference = capture(resizedCold.pictures)
            try {
                val reused = capture(resizedWarm.pictures)
                try { assertTrue("Reusing geometry changed the resized viewport pixels", resizedReference.sameAs(reused)) }
                finally { reused.recycle() }
            } finally { resizedReference.recycle() }
        }
    }

    @Test fun writesDuringPreparationAndProtectsInvisibleStrokesFromLowerButton() = withDenseNote { directory, id ->
        val release = CompletableDeferred<Unit>()
        var before = emptyList<OrderedEdits.Entry<EditorStroke>>()
        var eraseDown = 0L
        runInitialOpen(directory, id, prepare = true, beforePublish = { release.await() },
            onPreparation = { model, view, preparing ->
                if (preparing) {
                    check(view.initialInkPreparing)
                    before = model.edits.snapshot()
                    val start = SystemClock.uptimeMillis()
                    lowerButton(model, true)
                    touch(view, MotionEvent.ACTION_DOWN, 41f, 40f, start, 0)
                    lowerButton(model, false)
                    touch(view, MotionEvent.ACTION_MOVE, 61f, 41f, start, 6)
                    touch(view, MotionEvent.ACTION_UP, 80f, 42f, start, 12)
                    assertEquals(before, model.edits.snapshot())
                    assertEquals(EditorTool.PEN, model.effectiveTool())

                    val writing = start + 16
                    touch(view, MotionEvent.ACTION_DOWN, 125f, 125f, writing, 0)
                    touch(view, MotionEvent.ACTION_MOVE, 143f, 132f, writing, 8)
                    touch(view, MotionEvent.ACTION_UP, 165f, 136f, writing, 16)
                    whenVisible(view, { view.hasVisibleInitialTail && view.hasDrawnInitialInkPrefix }) {
                        assertFalse(view.hasCompleteInitialStrokeFrame)
                        val written = model.edits.snapshot().last().value
                        assertEquals(25, model.edits.entries.size)
                        model.chooseTool(EditorTool.LASSO)
                        val lassoDown = SystemClock.uptimeMillis()
                        touch(view, MotionEvent.ACTION_DOWN, 20f, 20f, lassoDown, 0)
                        touch(view, MotionEvent.ACTION_MOVE, 192f, 20f, lassoDown, 6)
                        touch(view, MotionEvent.ACTION_MOVE, 192f, 165f, lassoDown, 12)
                        touch(view, MotionEvent.ACTION_MOVE, 20f, 165f, lassoDown, 18)
                        touch(view, MotionEvent.ACTION_UP, 20f, 20f, lassoDown, 24)
                        whenVisible(view, { !model.ui.value.busy }) {
                            assertEquals(listOf(written), model.selectedStrokes())
                            model.clearSelection()
                            model.chooseTool(EditorTool.PEN)
                            lowerButton(model, true)
                            eraseDown = SystemClock.uptimeMillis()
                            touch(view, MotionEvent.ACTION_DOWN, 143f, 132f, eraseDown, 0)
                            lowerButton(model, false)
                            assertEquals(before, model.edits.snapshot())
                            assertEquals(EditorTool.ERASER, model.effectiveTool())
                            assertTrue(view.initialInkPreparing)
                            release.complete(Unit)
                        }
                    }
                }
            }, afterFirstFrame = { model, view ->
                assertTrue(eraseDown > 0)
                assertFalse(view.initialInkPreparing)
                assertEquals(EditorTool.ERASER, model.effectiveTool())
                touch(view, MotionEvent.ACTION_MOVE, 41f, 40f, eraseDown, 100)
                touch(view, MotionEvent.ACTION_UP, 41f, 40f, eraseDown, 108)
                assertEquals(before, model.edits.snapshot())
                assertFalse(model.edits.busy)
                assertEquals(EditorTool.PEN, model.effectiveTool())
            })
    }

    @Test fun compareDenseGeometryAfterResize() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureResizeGeometry") == "true")
        withDenseNote { directory, id ->
            val files = NoteFiles.open(directory.resolve("notes"))
            val entries = runBlocking(Dispatchers.IO) { NoteRepository(files).loadVisible(id, 1f) }
                .entries.map { it.id to it.value }
            val retained = runBlocking {
                InitialStrokeDrawing.record(entries, 1000, 1000, Matrix(), workerLimit = 4).geometry
            }
            assertTrue(retained.isNotEmpty())
            val resized = Matrix().apply { setScale(.8f, .8f) }
            repeat(3) { trial ->
                for (reuse in listOf(trial % 2 != 0, trial % 2 == 0)) {
                    val start = SystemClock.elapsedRealtimeNanos()
                    val recording = runBlocking {
                        InitialStrokeDrawing.record(entries, 800, 900, resized, workerLimit = 4,
                            previousGeometry = if (reuse) retained else emptyMap())
                    }
                    val duration = SystemClock.elapsedRealtimeNanos() - start
                    val reused = recording.geometry.count { (stroke, geometry) -> retained[stroke] === geometry }
                    assertEquals(if (reuse) retained.size else 0, reused)
                    ins.sendStatus(0, Bundle().apply {
                        putString("stream", "\nRESIZE_GEOMETRY trial=$trial reuse=$reuse reused=$reused elapsedUs=${duration / 1000}\n")
                    })
                }
            }
        }
    }

    @Test fun profileColdDrawingStages() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("profileColdDrawingStages") == "true")
        withDenseNote { directory, id ->
            val files = NoteFiles.open(directory.resolve("notes"))
            repeat(3) { trial ->
                val repository = NoteRepository(files)
                val started = SystemClock.elapsedRealtimeNanos()
                val loaded = runBlocking(Dispatchers.IO) { repository.loadVisible(id, 1f) }
                val decode = SystemClock.elapsedRealtimeNanos() - started
                val renderer = InkStrokeRenderer.createForDisplay().apply { retainVisible(emptyList()) }
                val picture = android.graphics.Picture()
                val recording = picture.beginRecording(1000, 1000)
                val transform = Matrix()
                var geometryNanos = 0L
                var recordingNanos = 0L
                try {
                    for (entry in loaded.entries) {
                        val startedGeometry = SystemClock.elapsedRealtimeNanos()
                        val geometry = renderer.geometry(entry.value.ink)
                        val startedRecording = SystemClock.elapsedRealtimeNanos()
                        renderer.drawPrepared(recording, geometry, transform)
                        geometryNanos += startedRecording - startedGeometry
                        recordingNanos += SystemClock.elapsedRealtimeNanos() - startedRecording
                    }
                } finally {
                    val finish = SystemClock.elapsedRealtimeNanos()
                    picture.endRecording()
                    recordingNanos += SystemClock.elapsedRealtimeNanos() - finish
                }
                ins.sendStatus(0, Bundle().apply {
                    putString("stream", "\nDRAW_STAGES trial=$trial strokes=${loaded.entries.size} decodeUs=${decode / 1000} " +
                        "localGeometryUs=${geometryNanos / 1000} pathRecordingUs=${recordingNanos / 1000}\n")
                })
            }
        }
    }

    @Test fun openDenseNoteFirstFrame() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureDenseInitialFrame") == "true")
        val trials = (args.getString("trials") ?: "3").toInt().also { require(it in 1..10) }
        val compareWorkerCounts = args.getString("comparePictureWorkers") == "true"
        val compareTileGeometry = args.getString("compareTileGeometry") == "true"
        val compareInitialPrefix = args.getString("compareInitialPrefix") == "true"
        val uneven = args.getString("unevenInitialFrame") == "true"
        val modes = when {
            compareInitialPrefix -> listOf("all-at-once" to null, "ordered-prefix" to null)
            compareTileGeometry -> listOf("tiles-rebuild" to 4, "tiles-reuse" to 4)
            compareWorkerCounts -> listOf("prepared-picture-2" to 2, "prepared-picture-4" to 4)
            uneven -> listOf("prepared-picture" to null)
            else -> listOf("synchronous-vectors" to null, "prepared-picture" to null)
        }
        withDenseNote(uneven = uneven) { directory, id ->
            repeat(trials) { trial ->
                val order = if (trial % 2 == 0) modes else modes.asReversed()
                for ((tag, workers) in order) {
                    val reuseForTiles = tag == "tiles-reuse"
                    val result = runInitialOpen(directory, id, prepare = tag != "synchronous-vectors", workerLimit = workers,
                        measureTiles = compareTileGeometry, reuseGeometry = !compareTileGeometry || reuseForTiles,
                        useInitialPrefix = !compareInitialPrefix || tag == "ordered-prefix")
                    if (compareTileGeometry) assertEquals(reuseForTiles, result.reusedGeometry > 0)
                    ins.sendStatus(0, Bundle().apply { putString("stream", "\nPERF dense-open $tag trial=$trial " +
                        "readyUs=${result.ready / 1000} firstInkUs=${result.firstInk / 1000} firstCompleteFrameUs=${result.firstFrame / 1000} " +
                        "heartbeatP95Us=${result.p95 / 1000} heartbeatMaxUs=${result.max / 1000} " +
                        "tileFrameUs=${result.tileFrame / 1000} reusedGeometry=${result.reusedGeometry}\n") })
                }
            }
        }
    }

    @Test fun reopenDenseNoteFirstFrame() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureDenseRepeatOpen") == "true")
        val trials = (args.getString("trials") ?: "3").toInt().also { require(it in 1..10) }
        val expectRepeatPreparation = args.getString("expectRepeatPreparation")?.toBooleanStrict()
        withDenseNote { directory, id ->
            repeat(trials) { trial ->
                val sharedStore = ViewModelStore()
                try {
                    val initial = runInitialOpen(directory, id, prepare = true, measureTiles = true,
                        sharedStore = sharedStore, closeAfterFrame = true)
                    val reopened = runInitialOpen(directory, id, prepare = true, measureTiles = true,
                        sharedStore = sharedStore, expectedPreparation = expectRepeatPreparation)
                    ins.sendStatus(0, Bundle().apply { putString("stream", "\nPERF dense-repeat-open trial=$trial " +
                        "initialReadyUs=${initial.ready / 1000} initialFrameUs=${initial.firstFrame / 1000} " +
                        "repeatReadyUs=${reopened.ready / 1000} repeatFrameUs=${reopened.firstFrame / 1000} " +
                        "repeatTileFrameUs=${reopened.tileFrame / 1000} repeatPrepared=${reopened.prepared}\n") })
                } finally { ins.runOnMainSync { sharedStore.clear() } }
            }
        }
    }

    @Test fun reopenDenseNoteFromDiskTiles() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureDiskOpening") == "true")
        val trials = (args.getString("trials") ?: "3").toInt().also { require(it in 1..10) }
        val rename = args.getString("renameBeforeDiskOpening") == "true"
        val measureOpeningPreview = args.getString("measureOpeningPreview") == "true"
        val edit = args.getString("editBeforeDiskOpening")
        require(edit == null || edit == "visible" || edit == "distant")
        val expectDiskHit = args.getString("expectDiskHitAfterEdit")?.toBooleanStrict()
            ?: (edit != "visible" && (!rename || args.getString("expectDiskHitAfterRename")?.toBooleanStrict() != false))
        withDenseNote { directory, id ->
            val cache = directory.resolve("tile-cache").also { check(it.mkdir()) }
            runInitialOpen(directory, id, prepare = true, measureTiles = true, closeAfterFrame = true, diskDirectory = cache)
            if (rename || edit != null) {
                val files = NoteFiles.open(directory.resolve("notes"))
                val repository = NoteRepository(files)
                if (rename) repository.rename(id, "Renamed after capturing tiles")
                if (edit != null) {
                    val manifest = files.read(id).manifest
                    val y = if (edit == "visible") 150f else 5000f
                    val ink = EditorStroke(stroke(350f, y, 128, 0xFFFF6020.toInt()))
                    val ref = StrokeRef(manifest.nextId, ink.storageId)
                    repository.save(NoteSnapshot(manifest.copy(strokes = listOf(ref), nextId = ref.id + 1L),
                        listOf(OrderedEdits.Entry(ref.id, ink)), loadedIds = setOf(ref.id)))
                }
            }
            var earlyFrames = 0
            repeat(trials) { trial ->
                for (useDisk in listOf(trial % 2 != 0, trial % 2 == 0)) {
                    val result = runInitialOpen(directory, id, prepare = true, measureTiles = true,
                        diskDirectory = cache, readDisk = useDisk, expectedPreparation = if (useDisk) null else true,
                        measureOpeningPreview = measureOpeningPreview)
                    assertEquals(useDisk && expectDiskHit, result.diskTileHit)
                    if (measureOpeningPreview) {
                        val expectPreview = useDisk && expectDiskHit
                        if (!expectPreview) assertEquals("An unverified frame must never be presented", 0L, result.previewFrame)
                        if (result.previewFrame in 1 until result.ready) earlyFrames++
                    }
                    ins.sendStatus(0, Bundle().apply { putString("stream", "\nPERF dense-disk-open disk=$useDisk trial=$trial " +
                        "readyUs=${result.ready / 1000} firstFrameUs=${result.firstFrame / 1000} " +
                        "tileFrameUs=${result.tileFrame / 1000} previewFrameUs=${result.previewFrame / 1000}\n") })
                }
            }
            if (measureOpeningPreview && expectDiskHit) {
                assertTrue("At least one trial must present a verified frame before the editor is ready", earlyFrames > 0)
            }
        }
    }

    @Test fun reopenDenseNoteAfterVisitingAnotherNote() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureNoteSwitch") == "true")
        val trials = (args.getString("trials") ?: "3").toInt().also { require(it in 1..10) }
        val expectReuse = args.getString("expectDecodedReuse")?.toBooleanStrict() ?: true
        withDenseNote { directory, id ->
            val files = NoteFiles.open(directory.resolve("notes"))
            val other = files.create("One visible stroke")
            val ink = EditorStroke(stroke(100f, 100f, 128, 0xff202b33.toInt()))
            val ref = StrokeRef(1L, ink.storageId)
            NoteRepository(files).save(NoteSnapshot(other.copy(strokes = listOf(ref), nextId = 2L),
                listOf(OrderedEdits.Entry(ref.id, ink))))
            repeat(trials) { trial ->
                val cache = directory.resolve("switch-tiles-$trial").also { check(it.mkdir()) }
                val store = ViewModelStore()
                try {
                    var original = emptyList<OrderedEdits.Entry<EditorStroke>>()
                    runInitialOpen(directory, id, prepare = true, measureTiles = true, sharedStore = store,
                        closeAfterFrame = true, diskDirectory = cache, expectedPreparation = null,
                        afterFirstFrame = { model, _ -> original = model.edits.snapshot() })
                    runInitialOpen(directory, other.info.id, prepare = true, sharedStore = store,
                        closeAfterFrame = true, expectedPreparation = false)
                    var reused = 0
                    val reopened = runInitialOpen(directory, id, prepare = true, measureTiles = true, sharedStore = store,
                        diskDirectory = cache, expectedPreparation = null, afterFirstFrame = { model, _ ->
                            val entries = model.edits.snapshot()
                            assertEquals(original.map { it.id }, entries.map { it.id })
                            reused = original.zip(entries).count { (before, after) -> before.value === after.value }
                        })
                    assertEquals(if (expectReuse) original.size else 0, reused)
                    assertTrue(reopened.diskTileHit)
                    ins.sendStatus(0, Bundle().apply { putString("stream", "\nPERF dense-note-switch trial=$trial " +
                        "readyUs=${reopened.ready / 1000} firstFrameUs=${reopened.firstFrame / 1000} " +
                        "reusedStrokes=$reused\n") })
                } finally { ins.runOnMainSync { store.clear() } }
            }
        }
    }

    private data class OpenResult(
        val ready: Long,
        val firstInk: Long,
        val firstFrame: Long,
        val p95: Long,
        val max: Long,
        val tileFrame: Long,
        val reusedGeometry: Int,
        val prepared: Boolean,
        val diskTileHit: Boolean,
        val previewFrame: Long,
    )

    private fun runInitialOpen(
        directory: File, id: String, prepare: Boolean,
        workerLimit: Int? = null,
        measureTiles: Boolean = false,
        reuseGeometry: Boolean = true,
        beforePublish: (suspend () -> Unit)? = null,
        onPreparation: ((EditorViewModel, InkCanvasView, Boolean) -> Unit)? = null,
        afterFirstFrame: ((EditorViewModel, InkCanvasView) -> Unit)? = null,
        sharedStore: ViewModelStore? = null,
        closeAfterFrame: Boolean = false,
        expectedPreparation: Boolean? = prepare,
        diskDirectory: File? = null,
        readDisk: Boolean = true,
        useInitialPrefix: Boolean = true,
        measureOpeningPreview: Boolean = false,
    ): OpenResult {
        val store = sharedStore ?: ViewModelStore()
        try {
            val model = runBlocking {
                val model = withContext(Dispatchers.Main) {
                    ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[EditorViewModel::class.java].also { it.start(directory) }
                }
                withTimeout(15000) { model.workspace.first { !it.working } }
                model
            }
            val firstFrame = CountDownLatch(1)
            val tilesReady = CountDownLatch(if (measureTiles) 1 else 0)
            val heartbeat = mutableListOf<Long>()
            var ready = 0L
            var firstInk = 0L
            var latency = 0L
            var tileLatency = 0L
            var reusedGeometry = 0
            var pendingObserved = false
            var diskTileHit = false
            var previewLatency = 0L
            ActivityScenario.launch(PerformanceActivity::class.java).use { scenario ->
                lateinit var view: InkCanvasView
                if (sharedStore != null || diskDirectory != null) {
                    val measured = CountDownLatch(1)
                    scenario.onActivity { activity ->
                        activity.setShowWhenLocked(true); activity.setTurnScreenOn(true)
                        val placeholder = FrameLayout(activity)
                        placeholder.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                            val width = right - left; val height = bottom - top
                            if (width > 0 && height > 0) {
                                model.viewport.size(width.toFloat(), height.toFloat())
                                measured.countDown()
                            }
                        }
                        activity.setContentView(placeholder)
                    }
                    assertTrue("Could not measure activity content", measured.await(10, TimeUnit.SECONDS))
                }
                scenario.onActivity { activity ->
                    if (diskDirectory != null && readDisk) model.closedTileDisk = ClosedStrokeTileDisk(diskDirectory)
                    activity.setShowWhenLocked(true); activity.setTurnScreenOn(true)
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val started = SystemClock.elapsedRealtimeNanos()
                    val timer = object : Runnable {
                        var last = started
                        override fun run() {
                            if (firstFrame.count == 0L || activity.isDestroyed) return
                            val now = SystemClock.elapsedRealtimeNanos()
                            heartbeat += now - last
                            last = now
                            handler.postDelayed(this, 16)
                        }
                    }
                    handler.post(timer)
                    if (measureOpeningPreview) activity.lifecycleScope.launch {
                        val preview = checkNotNull(model.openingNotePreview.first { it != null })
                        if (!model.workspace.value.working || model.workspace.value.current != null) return@launch
                        assertTrue(model.edits.snapshot().isEmpty())
                        var previewDrawn = false
                        val previewView = object : View(activity) {
                            override fun onDraw(canvas: Canvas) {
                                previewDrawn = preview.draw(canvas, width, height)
                            }
                        }
                        activity.setContentView(previewView)
                        previewView.viewTreeObserver.registerFrameCommitCallback {
                            if (previewDrawn) previewLatency = SystemClock.elapsedRealtimeNanos() - started
                        }
                    }
                    activity.lifecycleScope.launch {
                        model.workspace.first { it.current?.id == id && !it.working }
                        ready = SystemClock.elapsedRealtimeNanos() - started
                        view = InkCanvasView(activity, model, prepareInitialInk = prepare, onInitialInkPreparing = {
                            if (it) pendingObserved = true
                            onPreparation?.invoke(model, view, it)
                        })
                        view.initialInkWorkerLimit = workerLimit
                        view.reuseInitialGeometryForTiles = reuseGeometry
                        view.beforeInitialInkPublish = beforePublish
                        view.useInitialInkPrefix = useInitialPrefix
                        activity.setContentView(view)
                        view.viewTreeObserver.registerFrameCommitCallback(object : Runnable {
                            override fun run() {
                                if (firstInk == 0L && (view.hasDrawnInitialInkPrefix || view.hasCompleteInitialStrokeFrame))
                                    firstInk = SystemClock.elapsedRealtimeNanos() - started
                                if (!view.hasCompleteInitialStrokeFrame) {
                                    view.viewTreeObserver.registerFrameCommitCallback(this)
                                    return
                                }
                                if (firstFrame.count != 0L) {
                                    val now = SystemClock.elapsedRealtimeNanos()
                                    heartbeat += now - timer.last
                                    latency = now - started
                                    firstFrame.countDown()
                                }
                                if (measureTiles) {
                                    if (view.hasCompleteTileFrame) {
                                        tileLatency = SystemClock.elapsedRealtimeNanos() - started
                                        reusedGeometry = view.reusedInitialGeometryCount
                                        tilesReady.countDown()
                                    } else view.viewTreeObserver.registerFrameCommitCallback(this)
                                }
                            }
                        })
                    }
                    model.openNote(id)
                }
                assertTrue("Complete first frame was never submitted", firstFrame.await(30, TimeUnit.SECONDS))
                assertTrue("Complete tile frame was never submitted", tilesReady.await(30, TimeUnit.SECONDS))
                scenario.onActivity {
                    expectedPreparation?.let { assertEquals(it, pendingObserved) }
                    if (diskDirectory != null) diskTileHit = view.restoredInitialDiskTiles
                    afterFirstFrame?.invoke(model, view)
                    if (closeAfterFrame) model.closeNote()
                }
                if (closeAfterFrame) runBlocking {
                    withTimeout(15000) { model.workspace.first { it.current == null && !it.working } }
                    if (diskDirectory != null) withTimeout(15000) { checkNotNull(model.closedTileDiskWrite).join() }
                }
            }
            val samples = heartbeat.sorted()
            return OpenResult(ready, firstInk, latency, samples[(samples.lastIndex * .95).toInt()], samples.last(),
                tileLatency, reusedGeometry, pendingObserved, diskTileHit, previewLatency)
        } finally { if (sharedStore == null) ins.runOnMainSync { store.clear() } }
    }

    private fun withDenseNote(uneven: Boolean = false, action: (File, String) -> Unit) {
        val context = ins.targetContext
        check(context.packageName == "net.neomenia.misqnotes.probe")
        AppMessages.configure(context)
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "dense-first-frame-").toFile()
        try {
            val files = NoteFiles.open(File(directory, "notes"))
            val manifest = files.create("Dense first frame")
            val entries = List(if (uneven) 72 else 24) { index ->
                val x = 40f + index % 12 * 70
                val y = 40f + index / 12 * 40
                val count = if (uneven && index >= 18) 24 else 8000
                OrderedEdits.Entry(index + 1L, EditorStroke(stroke(x, y, count, 0x99202b33.toInt())))
            }
            val refs = entries.map { StrokeRef(it.id, it.value.storageId) }
            NoteRepository(files).save(NoteSnapshot(manifest.copy(strokes = refs, nextId = entries.size + 1L), entries))
            action(directory, manifest.info.id)
        } finally { directory.deleteRecursively() }
    }

    private fun stroke(x: Float, y: Float, count: Int, color: Int): Stroke {
        val brush = Brush.createWithColorIntArgb(StockBrushes.marker(), color, 3f, .01f)
        val inputs = MutableStrokeInputBatch()
        repeat(count) { i ->
            inputs.add(InputToolType.STYLUS, x + i * 50f / count, y + kotlin.math.sin(i * .2f) * 12, i * 8L,
                pressure = .3f + .4f * i / count)
        }
        return Stroke(brush, inputs)
    }

    private fun touch(view: InkCanvasView, action: Int, x: Float, y: Float, start: Long, offset: Long) {
        val pointer = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = view.width * x / Viewport.WIDTH
            this.y = view.width * y / Viewport.WIDTH
            pressure = .6f
        })
        val event = MotionEvent.obtain(start, start + offset, action, 1, pointer, coords,
            0, 0, 1f, 1f, 14, 0, InputDevice.SOURCE_STYLUS, 0)
        try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
    }

    private fun lowerButton(model: EditorViewModel, down: Boolean) {
        assertTrue(model.handlePenButton(18, "Xiaomi Focus Pen Mouse", 93, down, 0))
        model.buttonChanged()
    }

    private fun whenVisible(view: InkCanvasView, condition: () -> Boolean, action: () -> Unit) {
        val deadline = SystemClock.uptimeMillis() + 10000
        view.postOnAnimation(object : Runnable {
            override fun run() {
                if (condition()) action()
                else {
                    check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for an editable visible stroke" }
                    view.postOnAnimation(this)
                }
            }
        })
    }
}
