package jp.handwriting.note.editor

import net.neomenia.misqnotes.drawing.InkStrokeRenderer
import net.neomenia.misqnotes.drawing.LocalStrokeGeometry
import net.neomenia.misqnotes.drawing.WorldPoint
import android.graphics.*
import android.os.SystemClock
import android.view.View
import androidx.lifecycle.ViewModelStore
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StrokeTileCacheTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private fun stroke(y: Float, color: Int = 0x66123456, x: Float = 100f): EditorStroke {
        val inputs = MutableStrokeInputBatch()
        repeat(33) { i -> inputs.add(InputToolType.STYLUS, x+i*10f, y+12f*kotlin.math.sin(i*.2f), i*8L) }
        return EditorStroke(Stroke(Brush.createWithColorIntArgb(StockBrushes.marker(),color,12f,.001f),inputs))
    }
    private inner class Scene(val budget: Long = 80L*1024*1024) {
        var invalidations = 0
        var cache = StrokeTileCache({ invalidations++ }, budget)
            private set
        var noteId = "note"
        private var detachedTiles: StrokeTileCache.CompletedTiles? = null
        var entries = listOf(1L to stroke(100f),2L to stroke(310f,0xff235722.toInt()))
        var position = ViewPosition(1000f/512f)
        var offset = WorldPoint(0f,0f)
        var selected: EditorStroke? = null
        var gesture = false
        var selectionFactor = 1f
        var fallbackCalls = 0
        var preparedGeometry = emptyMap<Stroke, LocalStrokeGeometry>()
        val overlayEntries = mutableListOf<EditorStroke>()
        private val renderer = InkStrokeRenderer.createForDisplay()
        fun render(cached: Boolean = true, afterDraw: () -> Unit = {}): Bitmap {
            val result = Bitmap.createBitmap(512,512,Bitmap.Config.ARGB_8888)
            ins.runOnMainSync {
                val canvas = Canvas(result); canvas.drawColor(Color.WHITE)
                val scale=512f/Viewport.WIDTH*position.zoom
                val matrix=Matrix().apply { setValues(floatArrayOf(scale,0f,-position.left*scale,0f,scale,-position.top*scale,0f,0f,1f)) }
                fun drawStroke(target: Canvas, stroke: EditorStroke, isSelected: Boolean) {
                    val saved=target.save();target.concat(matrix)
                    if (isSelected) target.translate(offset.x,offset.y)
                    if(stroke.image!=null) EmbeddedImages.draw(target,stroke.image.resized(if(isSelected) selectionFactor else 1f))
                    else renderer.draw(target,stroke.ink,matrix)
                    target.restoreToCount(saved)
                }
                fun vectors(target: Canvas) {
                    fallbackCalls++
                    entries.forEach { (_,stroke) -> drawStroke(target, stroke, stroke === selected) }
                }
                if(cached) cache.draw(canvas,entries,position,512,512,offset,{it===selected},selectionFactor,gesture,
                    noteId = noteId, completed = detachedTiles.also { detachedTiles = null },
                    preparedGeometry = preparedGeometry.also { preparedGeometry = emptyMap() },
                    drawStroke = { target, stroke, isSelected ->
                        overlayEntries.add(stroke)
                        drawStroke(target, stroke, isSelected)
                    }, fallback = ::vectors)
                else vectors(canvas)
                afterDraw()
            }
            return result
        }
        fun settle() {
            val deadline=SystemClock.uptimeMillis()+10000
            while(true) {
                render().recycle()
                var done=false
                ins.runOnMainSync { done=cache.pendingCount==0 && cache.fallbackTiles==0 && !cache.needsRefinement }
                if(done) return
                check(SystemClock.uptimeMillis()<deadline) { "Tile preparation did not settle" }
                SystemClock.sleep(30)
            }
        }
        fun compare() {
            val actual=render();val reference=render(false)
            try {
                val a=IntArray(512*512);val b=IntArray(a.size)
                actual.getPixels(a,0,512,0,0,512,512);reference.getPixels(b,0,512,0,0,512,512)
                var different=0;var maxError=0
                for(i in a.indices) {
                    val error=maxOf(kotlin.math.abs(Color.red(a[i])-Color.red(b[i])),kotlin.math.abs(Color.green(a[i])-Color.green(b[i])),kotlin.math.abs(Color.blue(a[i])-Color.blue(b[i])))
                    if(error>3) different++
                    maxError=maxOf(maxError,error)
                }
                assertTrue("Raster seams, opacity or placement changed: pixels=$different maxError=$maxError", different<80)
            } finally { actual.recycle();reference.recycle() }
        }
        fun recreate() {
            detachedTiles = cache.detachCompletedTiles(noteId)
            cache = StrokeTileCache({ invalidations++ }, budget)
        }
        fun close() = ins.runOnMainSync { cache.close() }
    }
    @Test fun preparedGeometryKeepsTilePixelsIdentical() {
        val original = Scene()
        val reused = Scene()
        try {
            original.position = ViewPosition(1000f / 512f, 0f, 200000f)
            original.entries = listOf(1L to stroke(200100f), 2L to stroke(200107f, 0x88552322.toInt(), 170f))
            reused.position = original.position
            reused.entries = original.entries
            val renderer = InkStrokeRenderer.createForDisplay()
            reused.preparedGeometry = reused.entries.map { it.second.ink }.associateWith(renderer::geometry)
            original.settle()
            reused.settle()
            assertTrue(reused.cache.reusedInitialGeometry > 0)
            val expected = original.render()
            val actual = reused.render()
            try {
                assertTrue("A shared outline changed settled tile pixels", expected.sameAs(actual))
            } finally {
                expected.recycle()
                actual.recycle()
            }
        } finally {
            original.close()
            reused.close()
        }
    }

    @Test fun appendEraseMoveAndUndoKeepPixelsAndOnlyUpdateAffectedTiles() {
        val scene=Scene()
        try {
            scene.settle();scene.compare()
            val recorded=scene.cache.rasterizedTiles
            val fallback=scene.fallbackCalls
            scene.render().recycle()
            assertEquals(recorded,scene.cache.rasterizedTiles)
            assertEquals(fallback,scene.fallbackCalls)
            val original=scene.entries
            val appended = stroke(105f, 0x66994433)
            scene.entries = original + (3L to appended)
            scene.compare() // Both translucent strokes overlap and cross a tile edge.
            assertEquals("Only the reference image should draw all vectors", fallback + 1, scene.fallbackCalls)
            assertEquals(listOf(appended, appended), scene.overlayEntries)
            scene.settle();scene.compare()
            assertTrue(scene.cache.appendedStrokes>0)
            assertTrue("Unchanged lower tiles must remain cached",scene.cache.rasterizedTiles-recorded<=2)
            scene.entries=original;scene.settle();scene.compare()
            scene.selected=original.first().second;scene.offset=WorldPoint(280f,270f)
            scene.settle();scene.compare()
            scene.offset=WorldPoint(0f,0f);scene.selected=null
            scene.settle();scene.compare()
        } finally { scene.close() }
    }
    @Test fun gesturesReusePixelsThenRefineAndLargeCoordinatesStayAligned() {
        val scene=Scene()
        try {
            scene.settle();val before=scene.cache.rasterizedTiles
            scene.gesture=true;scene.position=ViewPosition(2000f/512f)
            scene.render().recycle()
            assertEquals("A pinch should transform existing pixels",before,scene.cache.rasterizedTiles)
            scene.gesture=false;SystemClock.sleep(180)
            scene.settle();scene.compare()
            scene.position=ViewPosition(2000f/512f,0f,200000f)
            scene.entries=listOf(1L to stroke(200100f))
            scene.settle();scene.compare()
            scene.position=ViewPosition(2000f/512f,64f,200064f)
            scene.settle();scene.compare()
        } finally { scene.close() }
    }
    @Test fun recreatedCacheUsesSameNoteTilesAndRejectsAnUnrelatedNote() {
        val scene = Scene()
        try {
            scene.settle()
            val retainedBytes = scene.cache.bytes
            val original = scene.render()
            ins.runOnMainSync { scene.recreate() }
            val recreated = scene.render()
            try { assertTrue("Recreated view should keep the same pixels", original.sameAs(recreated)) }
            finally { original.recycle(); recreated.recycle() }
            assertEquals(retainedBytes, scene.cache.bytes)
            assertEquals(0, scene.cache.rasterizedTiles)
            assertEquals(0, scene.cache.fallbackTiles)

            ins.runOnMainSync { scene.recreate() }
            scene.noteId = "another note"
            scene.render { assertTrue("Other notes must draw their own tiles", scene.cache.fallbackTiles > 0) }.recycle()
            scene.settle()
            ins.runOnMainSync { assertNull(scene.cache.detachCompletedTiles(null)) }
        } finally { scene.close() }
    }

    @Test fun reopenedCacheRequiresTheSameRevisionViewportAndStrokeIdentities() {
        val original = Scene()
        val reopened = Scene()
        try {
            original.settle()
            lateinit var closed: StrokeTileCache.ClosedTiles
            ins.runOnMainSync {
                closed = checkNotNull(original.cache.captureForReopen(original.noteId, "revision", original.position, 512, 512, original.entries))
            }
            reopened.entries = original.entries.map { (id, old) ->
                id to EditorStroke(Stroke(old.ink.brush, old.ink.inputs), old.storageId)
            }
            ins.runOnMainSync {
                assertFalse(reopened.cache.restoreAfterReopen(closed, reopened.noteId, "other revision", reopened.position, 512, 512, reopened.entries))
                assertFalse(reopened.cache.restoreAfterReopen(closed, "other note", "revision", reopened.position, 512, 512, reopened.entries))
                assertFalse(reopened.cache.restoreAfterReopen(closed, reopened.noteId, "revision", reopened.position.copy(top = 1f), 512, 512, reopened.entries))
                assertFalse(reopened.cache.restoreAfterReopen(closed, reopened.noteId, "revision", reopened.position, 512, 511, reopened.entries))
                val edited = listOf(1L to stroke(125f), reopened.entries.last())
                assertFalse(reopened.cache.restoreAfterReopen(closed, reopened.noteId, "revision", reopened.position, 512, 512, edited))
                assertTrue(reopened.cache.restoreAfterReopen(closed, reopened.noteId, "revision", reopened.position, 512, 512, reopened.entries))
            }
            val before = original.render()
            val after = reopened.render()
            try { assertTrue(before.sameAs(after)) }
            finally { before.recycle(); after.recycle() }
            assertEquals(0, reopened.cache.rasterizedTiles)
            assertEquals(0, reopened.cache.fallbackTiles)
            reopened.entries = reopened.entries.dropLast(1)
            reopened.settle()
            reopened.compare()
        } finally { original.close(); reopened.close() }
    }

    @Test fun diskTilesRoundTripExactlyAndRejectChangedRevisionOrPayload() = runBlocking {
        val scene = Scene()
        val directory = kotlin.io.path.createTempDirectory(ins.targetContext.cacheDir.toPath(), "disk-tiles-").toFile()
        try {
            scene.settle()
            lateinit var frame: StrokeTileCache.ClosedTiles
            ins.runOnMainSync {
                frame = checkNotNull(scene.cache.captureForReopen(scene.noteId, "revision", scene.position, 512, 512, scene.entries))
            }
            val disk = ClosedStrokeTileDisk(directory)
            disk.write(frame)
            suspend fun read(revision: String = frame.revision, width: Int = frame.width) =
                ClosedStrokeTileDisk(directory).read(frame.noteId, revision, frame.position, width, frame.height, frame.resolution, frame.strokes)

            val roundTrip = checkNotNull(read())
            assertEquals(frame.tiles.size, roundTrip.tiles.size)
            frame.tiles.zip(roundTrip.tiles).forEach { (original, restored) ->
                assertEquals(original.strokes, restored.strokes)
                assertTrue("The cached premultiplied pixels must round-trip exactly", original.bitmap.sameAs(restored.bitmap))
                restored.bitmap.recycle()
            }
            assertNull(read("changed revision"))
            assertNull(read(width = 511))
            val scale = frame.width / Viewport.WIDTH * frame.position.zoom
            val visibleBottom = frame.position.top + frame.height / scale
            suspend fun preview(bottom: Float = visibleBottom) =
                disk.readPreview(frame.noteId, frame.revision, frame.position, bottom, frame.strokes)
            assertNull(preview(Math.nextDown(visibleBottom)))
            val savedPreview = checkNotNull(preview())
            assertEquals(frame.tiles.size, savedPreview.tiles.size)
            val previewImage = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            val savedImage = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            try {
                savedPreview.draw(Canvas(previewImage))
                frame.draw(Canvas(savedImage))
                assertTrue(savedImage.sameAs(previewImage))
            } finally {
                previewImage.recycle()
                savedImage.recycle()
                savedPreview.tiles.forEach { it.bitmap.recycle() }
            }
            val file = directory.listFiles()!!.single()
            java.io.RandomAccessFile(file, "rw").use { corrupt ->
                val location = corrupt.length() - 33
                corrupt.seek(location)
                val original = corrupt.read()
                corrupt.seek(location)
                corrupt.write(original xor 1)
            }
            assertNull(read())
            assertNull(preview())
            disk.clear()
            assertFalse(file.exists())
        } finally { scene.close(); directory.deleteRecursively() }
    }

    @Test fun detachDropsPendingWorkAndRevalidatesEditedTiles() {
        val scene = Scene()
        try {
            scene.settle()
            val previous = scene.cache
            scene.selected = scene.entries.first().second
            scene.offset = WorldPoint(18f, 20f)
            scene.render {
                assertTrue(previous.pendingCount > 0)
                scene.recreate()
                assertEquals(0, previous.pendingCount)
                assertEquals(0L, previous.bytes)
            }.recycle()
            val invalidationsAfterDetach = scene.invalidations
            SystemClock.sleep(100)
            assertEquals(invalidationsAfterDetach, scene.invalidations)

            scene.selected = null
            scene.entries = listOf(1L to stroke(135f), scene.entries.last())
            scene.compare()
            scene.settle()
            scene.compare()
        } finally { scene.close() }
    }

    @Test fun recreatedViewDoesNotTakeAnotherModelsTiles() {
        val entries = listOf(OrderedEdits.Entry(1L, stroke(100f)))
        val fixture = kotlin.io.path.createTempDirectory(ins.targetContext.cacheDir.toPath(), "tile-ownership-").toFile()
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        lateinit var root: android.widget.FrameLayout
        lateinit var canvas: InkCanvasView
        try {
            val first = openTileTestNote(firstStore, fixture.resolve("first"))
            val second = openTileTestNote(secondStore, fixture.resolve("second"))
            androidx.test.core.app.ActivityScenario.launch(jp.handwriting.note.PerformanceActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setShowWhenLocked(true); activity.setTurnScreenOn(true)
                    activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    first.edits.restore(entries)
                    second.edits.restore(entries)
                    root = android.widget.FrameLayout(activity)
                    canvas = InkCanvasView(activity, first)
                    root.addView(canvas, -1, -1)
                    activity.setContentView(root)
                }
                fun awaitTiles() {
                    val deadline = SystemClock.uptimeMillis() + 10000
                    do {
                        var ready = false
                        scenario.onActivity { ready = canvas.hasCompleteTileFrame }
                        if (ready) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < deadline)
                    error("Editor view tiles did not settle")
                }
                awaitTiles()
                scenario.onActivity {
                    root.removeView(canvas)
                    val detached = checkNotNull(first.detachedStrokeTiles)
                    canvas = InkCanvasView(root.context, second)
                    root.addView(canvas, -1, -1)
                    val frame = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    try {
                        canvas.measure(View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY))
                        canvas.layout(0, 0, root.width, root.height)
                        canvas.draw(Canvas(frame))
                        assertSame(detached, first.detachedStrokeTiles)
                        assertFalse(canvas.hasCompleteTileFrame)
                    } finally { frame.recycle() }
                }
                awaitTiles()
                scenario.onActivity {
                    val older = canvas
                    canvas = InkCanvasView(root.context, second)
                    root.addView(canvas, -1, -1)
                    root.removeView(older)
                    assertNull("An older view must not leave tiles after its replacement attaches", second.detachedStrokeTiles)
                }
            }
        } finally {
            ins.runOnMainSync { firstStore.clear(); secondStore.clear() }
            fixture.deleteRecursively()
        }
    }

    @Test fun hardwareCanvasActuallyComposesPreparedTilesWithoutVectorReplay() {
        ins.uiAutomation.executeShellCommand("input keyevent 224").close()
        val ready=java.util.concurrent.CountDownLatch(1)
        val draws=java.util.concurrent.atomic.AtomicInteger()
        lateinit var view: android.view.View
        lateinit var cache: StrokeTileCache
        val entries=listOf(1L to stroke(100f),2L to stroke(310f))
        val renderer=InkStrokeRenderer.createForDisplay()
        androidx.test.core.app.ActivityScenario.launch(jp.handwriting.note.ProbeActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setShowWhenLocked(true);activity.setTurnScreenOn(true)
                activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                cache=StrokeTileCache({view.postInvalidateOnAnimation()})
                view=object: android.view.View(activity) {
                    override fun onDraw(canvas: Canvas) {
                        draws.incrementAndGet()
                        assertTrue(canvas.isHardwareAccelerated)
                        canvas.drawColor(Color.WHITE)
                        cache.draw(canvas,entries,ViewPosition(1000f/512f),512,512,WorldPoint(0f,0f),{false},1f,false,
                            drawStroke = { target, stroke, _ -> renderer.draw(target,stroke.ink,Matrix()) }) { target ->
                            entries.forEach { renderer.draw(target,it.second.ink,Matrix()) }
                        }
                        if(cache.fallbackTiles==0 && cache.pendingCount==0) ready.countDown()
                    }
                }
                val root=android.widget.FrameLayout(activity)
                root.addView(view,android.widget.FrameLayout.LayoutParams(512,512).apply { leftMargin=400;topMargin=400 })
                activity.setContentView(root)
            }
            try {
                assertTrue("GPU tiles never became ready (draws=${draws.get()})",ready.await(10,java.util.concurrent.TimeUnit.SECONDS))
                SystemClock.sleep(200)
                val bitmap=Bitmap.createBitmap(512,512,Bitmap.Config.ARGB_8888)
                val copied=java.util.concurrent.CountDownLatch(1);var code=-1
                scenario.onActivity { activity ->
                    val location=IntArray(2);view.getLocationInWindow(location)
                    android.view.PixelCopy.request(activity.window,Rect(location[0],location[1],location[0]+512,location[1]+512),bitmap,
                        { code=it;copied.countDown() },android.os.Handler(android.os.Looper.getMainLooper()))
                }
                assertTrue(copied.await(5,java.util.concurrent.TimeUnit.SECONDS));assertEquals(android.view.PixelCopy.SUCCESS,code)
                val expected=Bitmap.createBitmap(512,512,Bitmap.Config.ARGB_8888)
                try {
                    val target=Canvas(expected);target.drawColor(Color.WHITE)
                    entries.forEach { renderer.draw(target,it.second.ink,Matrix()) }
                    val actual=IntArray(512*512);val reference=IntArray(actual.size)
                    bitmap.getPixels(actual,0,512,0,0,512,512);expected.getPixels(reference,0,512,0,0,512,512)
                    val mismatches=actual.indices.count { i ->
                        maxOf(kotlin.math.abs(Color.red(actual[i])-Color.red(reference[i])),kotlin.math.abs(Color.green(actual[i])-Color.green(reference[i])),kotlin.math.abs(Color.blue(actual[i])-Color.blue(reference[i])))>3
                    }
                    assertTrue("Hardware tile composition differs: $mismatches pixels",mismatches<80)
                } finally { bitmap.recycle();expected.recycle() }
            } finally { ins.runOnMainSync { cache.close() } }
        }
    }
    @Test fun imagesPreserveLayerOrderAndSelectionResize() {
        val scene=Scene()
        val image=Bitmap.createBitmap(16,16,Bitmap.Config.ARGB_8888)
        image.eraseColor(0xAA3366CC.toInt())
        val encoded=java.io.ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG,100,it) }.toByteArray()
        image.recycle()
        val embedded=EditorStroke(jp.handwriting.note.storage.ImageRecord(jp.handwriting.note.storage.ImageData(encoded),220f,80f,100f,100f))
        try {
            scene.entries=listOf(1L to stroke(100f),2L to embedded,3L to stroke(130f,0x66773311))
            scene.settle();scene.compare()
            scene.selected=embedded;scene.offset=WorldPoint(140f,120f);scene.selectionFactor=1.7f
            scene.settle();scene.compare()
        } finally { scene.close() }
    }
    @Test fun memoryIsBoundedAndObsoleteWorkCannotRestoreErasedInk() {
        val scene=Scene(8L*1024*1024)
        try {
            scene.entries=(1L..300L).map { it to stroke(it.toFloat()*2) }
            scene.render().recycle()
            scene.entries=emptyList()
            scene.settle();scene.compare()
            SystemClock.sleep(200)
            scene.render().recycle()
            assertEquals(0,scene.cache.pendingCount)
            assertTrue(scene.cache.bytes<=scene.budget)
            scene.entries=(0 until 10).flatMap { i -> listOf((i*2+1L) to stroke(i*512f+100f),(i*2+2L) to stroke(i*512f+310f)) }
            for(i in 0 until 10) {
                scene.position=ViewPosition(1000f/512f,0f,i*512f)
                scene.settle()
                assertTrue(scene.cache.bytes<=scene.budget)
            }
            assertTrue("Exercise more tile allocations than the memory budget holds",scene.cache.rasterizedTiles>32)
            scene.position=ViewPosition(1000f/512f)
            scene.settle();scene.compare()
        } finally { scene.close() }
    }
}
