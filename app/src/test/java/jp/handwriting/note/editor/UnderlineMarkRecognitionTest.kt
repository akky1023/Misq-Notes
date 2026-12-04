package jp.handwriting.note.editor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnderlineMarkRecognitionTest {
    @Test
    fun recognizesLongLineBelowWideExistingInk() {
        val line = bounds(100f, 200f, 700f, 206f)
        val writing = listOf(
            bounds(110f, 120f, 230f, 180f),
            bounds(240f, 125f, 410f, 182f),
            bounds(420f, 122f, 560f, 184f),
            bounds(570f, 126f, 660f, 180f),
        )

        assertTrue(UnderlineMarkRecognition.matches(line, writing))
    }

    @Test
    fun requiresAHorizontalLineOfSufficientLength() {
        val writing = listOf(bounds(100f, 120f, 220f, 180f), bounds(230f, 120f, 360f, 180f),
            bounds(370f, 120f, 500f, 180f))

        assertFalse(UnderlineMarkRecognition.matches(bounds(100f, 200f, 180f, 206f), writing))
        assertFalse(UnderlineMarkRecognition.matches(bounds(100f, 200f, 700f, 300f), writing))
    }

    @Test
    fun requiresEnoughExistingInkAcrossMostOfTheLine() {
        val line = bounds(100f, 200f, 700f, 206f)

        assertFalse(UnderlineMarkRecognition.matches(line, listOf(
            bounds(110f, 120f, 230f, 180f), bounds(240f, 125f, 410f, 182f),
        )))
        assertFalse(UnderlineMarkRecognition.matches(line, listOf(
            bounds(110f, 120f, 200f, 180f), bounds(240f, 125f, 330f, 182f),
            bounds(420f, 122f, 500f, 184f),
        )))
    }

    @Test
    fun ignoresInkTooFarAboveOrBelowTheLine() {
        val line = bounds(100f, 200f, 700f, 206f)
        val writing = listOf(bounds(110f, 30f, 230f, 80f), bounds(240f, 30f, 410f, 80f),
            bounds(420f, 30f, 560f, 80f), bounds(570f, 30f, 660f, 80f))

        assertFalse(UnderlineMarkRecognition.matches(line, writing))
    }

    private fun bounds(left: Float, top: Float, right: Float, bottom: Float) =
        StrokeIndex.Bounds(left, top, right, bottom)
}
