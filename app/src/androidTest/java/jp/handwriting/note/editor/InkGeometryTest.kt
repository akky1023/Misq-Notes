package jp.handwriting.note.editor

import android.os.Bundle
import net.neomenia.misqnotes.drawing.CircularEraser
import net.neomenia.misqnotes.drawing.SweepGeometry
import net.neomenia.misqnotes.drawing.WorldPoint
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.geometry.AffineTransform
import androidx.ink.geometry.ImmutableBox
import androidx.ink.geometry.ImmutableSegment
import androidx.ink.geometry.ImmutableVec
import androidx.ink.geometry.Intersection.intersects
import androidx.ink.geometry.MutableVec
import androidx.ink.geometry.PartitionedMesh
import androidx.ink.storage.decode
import androidx.ink.storage.encode
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInputBatch
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InkGeometryTest {
    @Test fun longLassoSelectionAgainstDenseStroke() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureDenseEraser") == "true")
        val path = List(4096) { index ->
            val angle = index * (2.0 * Math.PI / 4096)
            WorldPoint((500 + 300 * kotlin.math.cos(angle)).toFloat(), (500 + 300 * kotlin.math.sin(angle)).toFloat())
        }
        val outside = List(2048) { index -> WorldPoint(728f + index * .008f, 733f + (index % 7) * .4f) }
        val samples = List(10) {
            val start = System.nanoTime()
            val lasso = LassoGeometry(path)
            val selected = outside.zipWithNext().any { (a, b) -> lasso.intersects(a, b) }
            val elapsed = (System.nanoTime() - start) / 1_000_000.0
            assertFalse(selected)
            assertTrue(lasso.intersects(WorldPoint(100f, 500f), WorldPoint(900f, 500f)))
            assertTrue(lasso.contains(WorldPoint(500f, 500f)))
            elapsed
        }.drop(3).sorted()
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "\nLASSO polygon=4096 segments=2047 medianMs=${samples[3]} samplesMs=$samples\n")
        })
    }

    @Test fun denseOutlineMissesFromEraserGesture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureDenseEraser") == "true")
        val inputs = MutableStrokeInputBatch()
        repeat(8_000) { i ->
            val angle = i * (2.0 * Math.PI / 8_000)
            val radius = 300.0 + 20.0 * kotlin.math.sin(angle * 160)
            inputs.add(InputToolType.STYLUS, (500 + radius * kotlin.math.cos(angle)).toFloat(),
                (500 + radius * kotlin.math.sin(angle)).toFloat(), i * 4L)
        }
        val stroke = EditorStroke(Stroke(Brush.createWithColorIntArgb(StockBrushes.marker(), 0xff202b33.toInt(), 4f, .02f), inputs))
        val samples = mutableListOf<Double>()
        instrumentation.runOnMainSync {
            val model = EditorViewModel()
            model.edits.restore(listOf(OrderedEdits.Entry(1L, stroke)))
            repeat(10) { trial ->
                val contact = model.edits.beginErase()
                val start = System.nanoTime()
                repeat(160) { step ->
                    val x = 450f + step * .625f
                    model.erase(contact, x, 510f, x + .625f, 510f, 12f)
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000.0
                model.edits.endErase(contact)
                assertEquals(1, model.edits.entries.size)
                assertFalse(model.edits.canUndo)
                if (trial >= 3) samples += elapsed
            }
        }
        val ordered = samples.sorted()
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "\nERASER dense-outline-miss contacts=160 medianMs=${ordered[3]} samplesMs=$ordered\n")
        })
    }

    private fun denseCornerMesh(points: Int): PartitionedMesh {
        val inputs = MutableStrokeInputBatch()
        repeat(points) { i ->
            val x = 9f + i * .35f
            val y = (9 + 6 * (1 - kotlin.math.cos(i * .55))).toFloat()
            inputs.add(InputToolType.STYLUS, x, y, i * 4L)
        }
        val brush = Brush.createWithColorIntArgb(StockBrushes.marker(), 0xff202b33.toInt(), .5f, .01f)
        return Stroke(brush, inputs).shape.also { mesh ->
            val vertices = (0 until mesh.getRenderGroupCount()).sumOf { group ->
                (0 until mesh.getOutlineCount(group)).sumOf { outline -> mesh.getOutlineVertexCount(group, outline) }
            }
            assertTrue("Expected a dense outline, found $vertices vertices", vertices >= 512)
            val corner = ImmutableBox.fromTwoPoints(ImmutableVec(-10f, -10f), ImmutableVec(10f, 10f))
            assertTrue("The eraser's bounding box must overlap actual ink", corner.intersects(mesh, AffineTransform.IDENTITY))
        }
    }

    @Test fun denseOutlineCornerMissesFromEraserGesture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureDenseEraser") == "true")
        val mesh = denseCornerMesh(8_000)
        val coldStart = System.nanoTime()
        val coldHit = CircularEraser.hits(mesh, 0f, 0f, 0f, 0f, 10f)
        val coldMs = (System.nanoTime() - coldStart) / 1_000_000.0
        assertFalse(coldHit)
        val samples = List(10) {
            var hits = 0
            val start = System.nanoTime()
            repeat(160) { step ->
                val x = step * .002f
                if (CircularEraser.hits(mesh, x, 0f, x + .002f, 0f, 10f)) hits++
            }
            val elapsed = (System.nanoTime() - start) / 1_000_000.0
            assertEquals(0, hits)
            elapsed
        }.drop(3).sorted()
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "\nERASER dense-corner-miss contacts=160 coldMs=$coldMs medianMs=${samples[3]} samplesMs=$samples\n")
        })
    }

    @Test fun denseOutlineKeepsExactEraserCornerAndSweepHits() {
        val mesh = denseCornerMesh(2_200)
        repeat(2) {
            assertFalse(CircularEraser.hits(mesh, 0f, 0f, 0f, 0f, 10f))
            assertTrue(CircularEraser.hits(mesh, 3f, 3f, 3f, 3f, 10f))
            assertTrue(CircularEraser.hits(mesh, 0f, 0f, 4f, 0f, 12f))
        }
    }

    @Test fun coldDenseOutlineCornerMisses() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("measureDenseEraser") == "true")
        val samples = List(7) {
            val mesh = denseCornerMesh(8_000)
            val start = System.nanoTime()
            val hit = CircularEraser.hits(mesh, 0f, 0f, 0f, 0f, 10f)
            val elapsed = (System.nanoTime() - start) / 1_000_000.0
            assertFalse(hit)
            elapsed
        }
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "\nERASER cold-dense-corner-miss freshMeshes=${samples.size} medianMs=${samples.sorted()[3]} samplesMs=$samples\n")
        })
    }

    @Test fun eraserMatchesTheOriginalOutlineScanAcrossSeededSweeps() {
        val random = Random(0x6c25)
        val brush = Brush.createWithColorIntArgb(StockBrushes.marker(), 0xff202b33.toInt(), .5f, .01f)
        repeat(4) { quadrant ->
            val x = if (quadrant < 2) 0f else 100_000f
            val y = if (quadrant < 2) 0f else -80_000f
            val sx = if (quadrant % 2 == 0) 1f else -1f
            val sy = if (quadrant < 2) 1f else -1f
            val inputs = MutableStrokeInputBatch()
                .add(InputToolType.STYLUS, x + sx * 9f, y + sy * 9f, 0)
                .add(InputToolType.STYLUS, x + sx * 12f, y + sy * 9f, 20)
                .add(InputToolType.STYLUS, x + sx * 14f, y + sy * 13f, 40)
            val mesh = Stroke(brush, inputs).shape
            assertFalse(CircularEraser.hits(mesh, x, y, x, y, 10f))
            repeat(250) { sample ->
                val x0 = x + (random.nextFloat() - .5f) * 40f
                val y0 = y + (random.nextFloat() - .5f) * 40f
                val x1 = if (sample % 3 == 0) x0 else x0 + (random.nextFloat() - .5f) * 30f
                val y1 = if (sample % 3 == 0) y0 else y0 + (random.nextFloat() - .5f) * 30f
                val radius = when (sample % 7) {
                    0 -> 0f
                    1 -> 0.000001f
                    2 -> -10f
                    else -> .25f + random.nextFloat() * 20f
                }
                assertEquals("quadrant=$quadrant sweep=$sample",
                    exactPriorHit(mesh, x0, y0, x1, y1, radius), CircularEraser.hits(mesh, x0, y0, x1, y1, radius))
            }
        }
        val dense = denseCornerMesh(2_200)
        repeat(10) { step ->
            val x = step * .025f
            assertEquals(exactPriorHit(dense, x, 0f, x + .025f, 0f, 10f),
                CircularEraser.hits(dense, x, 0f, x + .025f, 0f, 10f))
        }
    }

    private fun exactPriorHit(mesh: PartitionedMesh, x0: Float, y0: Float, x1: Float, y1: Float, radius: Float): Boolean {
        val start = ImmutableVec(x0, y0)
        if (start.intersects(mesh, AffineTransform.IDENTITY) ||
            ImmutableSegment(start, ImmutableVec(x1, y1)).intersects(mesh, AffineTransform.IDENTITY)) return true
        val extent = abs(radius)
        val left = Math.nextDown(minOf(x0, x1) - extent)
        val top = Math.nextDown(minOf(y0, y1) - extent)
        val right = Math.nextUp(maxOf(x0, x1) + extent)
        val bottom = Math.nextUp(maxOf(y0, y1) + extent)
        if (left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            !ImmutableBox.fromTwoPoints(ImmutableVec(left, top), ImmutableVec(right, bottom))
                .intersects(mesh, AffineTransform.IDENTITY)) return false
        val point = MutableVec()
        for (group in 0 until mesh.getRenderGroupCount()) for (outline in 0 until mesh.getOutlineCount(group)) {
            val count = mesh.getOutlineVertexCount(group, outline)
            if (count == 0) continue
            mesh.populateOutlinePosition(group, outline, count - 1, point)
            for (vertex in 0 until count) {
                val previousX = point.x; val previousY = point.y
                mesh.populateOutlinePosition(group, outline, vertex, point)
                if (SweepGeometry.segmentDistanceSquared(x0, y0, x1, y1, previousX, previousY, point.x, point.y) <= radius * radius) return true
            }
        }
        return false
    }

    @Test fun circularEraserRejectsSquareCornersAndCoversFastSweeps() {
        fun line(x: Float, y: Float): Stroke {
            val inputs = MutableStrokeInputBatch()
                .add(InputToolType.STYLUS, x, y, 0)
                .add(InputToolType.STYLUS, x + 2f, y, 20)
            return Stroke(Brush.createWithColorIntArgb(StockBrushes.marker(), 0xFF202B33.toInt(), 0.2f, 0.01f), inputs)
        }
        assertFalse(CircularEraser.hits(line(9f, 9f).shape, 0f, 0f, 0f, 0f, 10f))
        assertTrue(CircularEraser.hits(line(6f, 6f).shape, 0f, 0f, 0f, 0f, 10f))
        assertTrue(CircularEraser.hits(line(50f, 9f).shape, 0f, 0f, 100f, 0f, 10f))
        assertFalse(CircularEraser.hits(line(50f, 11f).shape, 0f, 0f, 100f, 0f, 10f))
        assertTrue(CircularEraser.hits(line(50f, 11f).shape, 0f, 0f, 100f, 0f, 12f))
    }
    private fun stroke(): EditorStroke {
        val inputs = MutableStrokeInputBatch()
        inputs.add(InputToolType.STYLUS, 50f, 100f, 0, pressure = 0.2f)
        inputs.add(InputToolType.STYLUS, 150f, 100f, 100, pressure = 0.8f)
        return EditorStroke(Stroke(Brush.createWithColorIntArgb(StockBrushes.pressurePen(), 0xFF202B33.toInt(), 3f, 0.1f), inputs))
    }
    @Test fun sweptEraserHitsBetweenSamplesAndUndoRestoresTheWholeStroke() {
        val model = EditorViewModel()
        val op = model.edits.reserveStroke()
        model.edits.resolveStroke(op, stroke())
        val erase = model.edits.beginErase()
        model.erase(erase, 100f, 50f, 100f, 150f, 10f)
        model.edits.endErase(erase)
        assertEquals(0, model.edits.entries.size)
        model.edits.undo()
        assertEquals(1, model.edits.entries.size)
    }
    @Test fun distantEraserDoesNotDeleteStroke() {
        val model = EditorViewModel()
        val op = model.edits.reserveStroke()
        model.edits.resolveStroke(op, stroke())
        val erase = model.edits.beginErase()
        model.erase(erase, 600f, 500f, 700f, 500f, 10f)
        model.edits.endErase(erase)
        assertEquals(1, model.edits.entries.size)
    }
    @Test fun inkStoragePreservesCoordinatesAndPressureWithoutMeshData() {
        val original = stroke().ink.inputs
        val output = ByteArrayOutputStream()
        original.encode(output)
        val decoded = StrokeInputBatch.decode(ByteArrayInputStream(output.toByteArray()))
        assertEquals(original.size, decoded.size)
        for (i in 0 until original.size) {
            assertEquals(original[i].x, decoded[i].x, 0.01f)
            assertEquals(original[i].y, decoded[i].y, 0.01f)
            assertEquals(original[i].pressure, decoded[i].pressure, 0.001f)
        }
    }
}
