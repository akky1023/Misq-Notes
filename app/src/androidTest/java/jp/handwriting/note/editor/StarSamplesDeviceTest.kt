package jp.handwriting.note.editor

import android.os.Bundle
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.test.platform.app.InstrumentationRegistry
import jp.handwriting.note.storage.NoteFiles
import jp.handwriting.note.storage.NoteRepository
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Opt-in checks of the supplied `stars` note and synthetic Ink strokes. */
class StarSamplesDeviceTest {
    @Test fun recognizesSuppliedStarsIndividually() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("starSamples") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = NoteRepository(NoteFiles.open(File(context.filesDir, "notes")))
        val note = repository.list().single { it.title == "stars" }
        val loaded = repository.load(note.id)
        assertEquals(20, loaded.entries.size)
        val rows = StarPreviewRows.group(loaded.entries.map { entry ->
            val b = checkNotNull(entry.value.bounds)
            StrokeIndex.Bounds(b.xMin, b.yMin, b.xMax, b.yMax)
        })
        assertEquals("Twenty supplied stars occupy four rows", 4, rows.size)
        loaded.entries.forEach { entry ->
            val ink = entry.value.ink
            val points = List(ink.inputs.size) { i ->
                val p = ink.inputs[i]
                SingleStrokeStar.Point(p.x, p.y)
            }
            assertTrue("Supplied stroke ${entry.id}", SingleStrokeStar.matches(points))
            assertTrue("Supplied Ink inputs ${entry.id}", SingleStrokeStar.matches(ink.inputs))
            points.chunked((points.size + 1) / 2).forEach {
                assertFalse("Separate strokes must not form a star", SingleStrokeStar.matches(it))
            }
        }
    }

    @Test fun comparesDenseInkStrokeClassification() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureDenseStars") == "true")
        val star = (0..5).map { index ->
            val angle = -PI / 2 + (index % 5) * 4 * PI / 5
            SingleStrokeStar.Point((500 + 150 * cos(angle)).toFloat(), (500 + 150 * sin(angle)).toFloat())
        }
        val horizontal = listOf(SingleStrokeStar.Point(100f, 500f), SingleStrokeStar.Point(900f, 500f))
        val diagonal = listOf(SingleStrokeStar.Point(100f, 100f), SingleStrokeStar.Point(900f, 900f))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val iterations = 8
        for ((label, vertices, expected) in listOf(
            Triple("horizontal", horizontal, false),
            Triple("diagonal", diagonal, false),
            Triple("pentagram", star, true),
        )) {
            val ink = denseStroke(vertices)
            val inputs = ink.inputs
            assertEquals("$label input count", 8_001, inputs.size)
            val legacy = {
                SingleStrokeStar.matches(List(inputs.size) { index ->
                    val point = inputs[index]
                    SingleStrokeStar.Point(point.x, point.y)
                })
            }
            val directly = { SingleStrokeStar.matches(inputs) }
            repeat(5) {
                assertEquals("$label via points", expected, legacy())
                assertEquals("$label via Ink input", expected, directly())
            }
            fun measure(classify: () -> Boolean): Double {
                var count = 0
                val start = System.nanoTime()
                repeat(iterations) { if (classify()) count++ }
                val milliseconds = (System.nanoTime() - start) / (1_000_000.0 * iterations)
                assertEquals(label, if (expected) iterations else 0, count)
                return milliseconds
            }
            val legacyMs = mutableListOf<Double>()
            val directMs = mutableListOf<Double>()
            repeat(11) { trial ->
                if (trial % 2 == 0) {
                    legacyMs += measure(legacy)
                    directMs += measure(directly)
                } else {
                    directMs += measure(directly)
                    legacyMs += measure(legacy)
                }
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nSTAR_CLASSIFICATION shape=$label inputs=${inputs.size} matched=$expected" +
                    " legacyMedianMs=${legacyMs.sorted()[legacyMs.size / 2]} directMedianMs=${directMs.sorted()[directMs.size / 2]}" +
                    " legacySamplesMs=$legacyMs directSamplesMs=$directMs\n")
            })
        }
    }

    private fun denseStroke(vertices: List<SingleStrokeStar.Point>): Stroke {
        val inputs = MutableStrokeInputBatch()
        val pointsPerEdge = 8_000 / (vertices.size - 1)
        var time = 0L
        vertices.zipWithNext().forEach { (start, end) ->
            repeat(pointsPerEdge) { index ->
                val fraction = index.toFloat() / pointsPerEdge
                val x = start.x + fraction * (end.x - start.x)
                val y = start.y + fraction * (end.y - start.y)
                inputs.add(InputToolType.STYLUS, x, y, time)
                time += 4L
            }
        }
        val end = vertices.last()
        inputs.add(InputToolType.STYLUS, end.x, end.y, time)
        val brush = Brush.createWithColorIntArgb(StockBrushes.marker(), 0xFF202B33.toInt(), 4f, 0.05f)
        return Stroke(brush, inputs)
    }
}
