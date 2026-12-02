package jp.handwriting.note.editor

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Picture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import net.neomenia.misqnotes.drawing.InkStrokeRenderer

/** Records the existing vector renderer off the UI thread for a dense initial viewport. */
@OptIn(ExperimentalCoroutinesApi::class)
internal object InitialStrokeDrawing {
    private const val MIN_POINTS = 20_000L
    private val workers = Dispatchers.Default.limitedParallelism(2)

    fun needsPreparation(entries: List<Pair<Long, EditorStroke>>): Boolean =
        entries.sumOf { it.second.inkOrNull?.inputs?.size?.toLong() ?: 0L } >= MIN_POINTS

    suspend fun record(
        entries: List<Pair<Long, EditorStroke>>,
        width: Int,
        height: Int,
        transform: Matrix,
    ): List<Picture> = coroutineScope {
        val totalPoints = entries.sumOf { points(it.second) }
        var pointsInFirst = 0L
        val second = entries.indexOfFirst {
            val split = pointsInFirst >= totalPoints / 2
            pointsInFirst += points(it.second)
            split
        }
        val groups = if (second > 0) listOf(entries.subList(0, second), entries.subList(second, entries.size)) else listOf(entries)
        groups.map { group -> async(workers) {
            val renderer = InkStrokeRenderer.createForDisplay().apply { retainVisible(emptyList()) }
            val drawing = Picture()
            val canvas = drawing.beginRecording(width, height)
            val matrix = Matrix(transform)
            try {
                canvas.concat(matrix)
                for ((_, entry) in group) {
                    ensureActive()
                    val image = entry.image
                    if (image != null) EmbeddedImages.draw(canvas, image)
                    else renderer.draw(canvas, entry.ink, matrix)
                }
            } finally { drawing.endRecording() }
            drawing
        } }.awaitAll()
    }

    fun draw(canvas: Canvas, pictures: List<Picture>) {
        pictures.forEach(canvas::drawPicture)
    }

    private fun points(stroke: EditorStroke): Long = stroke.inkOrNull?.inputs?.size?.toLong() ?: 1L
}
