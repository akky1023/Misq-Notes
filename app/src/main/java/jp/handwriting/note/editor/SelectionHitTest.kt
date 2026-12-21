package jp.handwriting.note.editor

import net.neomenia.misqnotes.drawing.WorldPoint

/** The selection's touch margin stays eight screen pixels at every zoom level. */
internal object SelectionHitTest {
    fun contains(
        bounds: StrokeIndex.Bounds?,
        offset: WorldPoint,
        x: Float,
        y: Float,
        scale: Float,
        extraPadding: Float = 0f,
    ): Boolean {
        if (bounds == null || !x.isFinite() || !y.isFinite() || !scale.isFinite() || scale <= 0f) return false
        val padding = 8f / scale + extraPadding.coerceAtLeast(0f)
        return x >= bounds.left + offset.x - padding && x <= bounds.right + offset.x + padding &&
            y >= bounds.top + offset.y - padding && y <= bounds.bottom + offset.y + padding
    }
}
