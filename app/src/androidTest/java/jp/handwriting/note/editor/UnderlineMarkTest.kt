package jp.handwriting.note.editor

import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.handwriting.note.storage.NoteRepository
import net.neomenia.misqnotes.drawing.InkBrushes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UnderlineMarkTest {
    @Test fun markerUsesWritingOrderAndSurvivesMovingAndEncoding() = runBlocking {
        withContext(Dispatchers.Main) {
            val editor = EditorViewModel()
            val heading = listOf(stroke(110f, 190f, 150f), stroke(200f, 270f, 150f), stroke(280f, 370f, 150f))
            val headingIds = heading.map { editor.edits.reserveStroke() }
            val underlineId = editor.edits.reserveStroke()
            editor.resolveCompletedStroke(underlineId, stroke(100f, 380f, 190f, highlighter = true))
            headingIds.zip(heading).forEach { (id, ink) -> editor.resolveCompletedStroke(id, ink) }

            val entry = editor.edits.snapshot().last()
            assertTrue(entry.value.underlineMark)
            val moved = entry.value.translated(20f, 60f)
            val reloaded = NoteRepository.decodeStroke(moved.storageId, NoteRepository.encodeStroke(moved))
            assertTrue(reloaded.underlineMark)

            val ordinary = EditorStroke(heading.first())
            val oldFormat = NoteRepository.decodeStroke(ordinary.storageId, NoteRepository.encodeStroke(ordinary))
            assertFalse(oldFormat.underlineMark)
        }
    }

    @Test fun underlineMarkDefaultsToHighlighterOnlyAndRespectsPerPenToggle() = runBlocking {
        withContext(Dispatchers.Main) {
            val editor = EditorViewModel()
            listOf(stroke(110f, 190f, 150f), stroke(200f, 270f, 150f), stroke(280f, 370f, 150f)).forEach { ink ->
                editor.resolveCompletedStroke(editor.edits.reserveStroke(), ink)
            }

            // Default: pen is OFF, highlighter is ON.
            editor.resolveCompletedStroke(editor.edits.reserveStroke(), stroke(100f, 380f, 190f, highlighter = false))
            assertFalse(editor.edits.snapshot().last().value.underlineMark)

            editor.resolveCompletedStroke(editor.edits.reserveStroke(), stroke(100f, 380f, 190f, highlighter = true))
            assertTrue(editor.edits.snapshot().last().value.underlineMark)

            // Flip both: pen ON, highlighter OFF.
            editor.underlineMark(EditorTool.PEN, true)
            editor.underlineMark(EditorTool.HIGHLIGHTER, false)

            editor.resolveCompletedStroke(editor.edits.reserveStroke(), stroke(100f, 380f, 190f, highlighter = false))
            assertTrue(editor.edits.snapshot().last().value.underlineMark)

            editor.resolveCompletedStroke(editor.edits.reserveStroke(), stroke(100f, 380f, 190f, highlighter = true))
            assertFalse(editor.edits.snapshot().last().value.underlineMark)
        }
    }

    @Test fun addingWritingAboveACompletedLineDoesNotMarkIt() = runBlocking {
        withContext(Dispatchers.Main) {
            val editor = EditorViewModel()
            val underlineId = editor.edits.reserveStroke()
            editor.resolveCompletedStroke(underlineId, stroke(100f, 380f, 190f, highlighter = true))
            listOf(stroke(110f, 190f, 150f), stroke(200f, 270f, 150f), stroke(280f, 370f, 150f)).forEach { ink ->
                editor.resolveCompletedStroke(editor.edits.reserveStroke(), ink)
            }
            assertFalse(editor.edits.snapshot().first().value.underlineMark)
        }
    }

    private fun stroke(left: Float, right: Float, y: Float, highlighter: Boolean = false): Stroke {
        val family = if (highlighter) InkBrushes.highlighter else StockBrushes.marker()
        val brush = Brush.createWithColorIntArgb(family, 0xFF202B33.toInt(), 3f, 0.1f)
        val inputs = MutableStrokeInputBatch().add(InputToolType.STYLUS, left, y, 0)
            .add(InputToolType.STYLUS, right, y, 10)
        return Stroke(brush, inputs)
    }
}
