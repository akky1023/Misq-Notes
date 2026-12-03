package jp.handwriting.note.editor

import android.graphics.Canvas
import android.graphics.RectF
import jp.handwriting.note.storage.NotePaper

/** A verified frame that can be drawn before the editor has restored its strokes. */
internal data class OpeningNotePreview(val paper: NotePaper, val frame: StrokeTileCache.ClosedTiles) {
    fun draw(canvas: Canvas, width: Int, height: Int): Boolean {
        if (width != frame.width || height != frame.height) return false
        val position = frame.position
        val scale = width / Viewport.WIDTH * position.zoom
        val bounds = RectF(position.left, position.top, position.left + width / scale, position.top + height / scale)
        canvas.save()
        try {
            canvas.translate(-position.left * scale, -position.top * scale)
            canvas.scale(scale, scale)
            PaperRenderer.draw(canvas, paper, bounds, scale)
        } finally {
            canvas.restore()
        }
        frame.draw(canvas)
        return true
    }
}
