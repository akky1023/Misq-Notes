package jp.handwriting.note.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class UnderlinePreviewRowsTest {
    @Test
    fun eachPreviewBandIncludesTheHeadingAboveItsUnderline() {
        val rows = UnderlinePreviewRows.group(listOf(
            StrokeIndex.Bounds(100f, 200f, 700f, 206f),
            StrokeIndex.Bounds(100f, 500f, 700f, 206f + 300f),
        ))

        assertEquals(2, rows.size)
        assertEquals(50f, rows.first().top, 0f)
        assertEquals(350f, rows.last().top, 0f)
    }
}
