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
    private const val DEFAULT_WORKERS = 2
    private const val MAX_WORKERS = 4
    private const val MIN_POINTS_FOR_MORE_WORKERS = 96_000L
    private const val MAX_POINTS_FOR_MORE_WORKERS = 256_000L
    private const val MIN_HEAP_FOR_MORE_WORKERS = 192L * 1024 * 1024
    private val workers = Dispatchers.Default.limitedParallelism(MAX_WORKERS)

    fun needsPreparation(entries: List<Pair<Long, EditorStroke>>): Boolean =
        entries.sumOf { it.second.inkOrNull?.inputs?.size?.toLong() ?: 0L } >= MIN_POINTS

    suspend fun record(
        entries: List<Pair<Long, EditorStroke>>,
        width: Int,
        height: Int,
        transform: Matrix,
        workerLimit: Int? = null,
    ): List<Picture> = coroutineScope {
        require(workerLimit == null || workerLimit == DEFAULT_WORKERS || workerLimit == MAX_WORKERS)
        val totalPoints = entries.sumOf { points(it.second) }
        val limit = workerLimit ?: recommendedWorkers(totalPoints)
        val groups = groups(entries, totalPoints, limit)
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

    private fun recommendedWorkers(totalPoints: Long): Int {
        val runtime = Runtime.getRuntime()
        val heap = runtime.maxMemory()
        val used = runtime.totalMemory() - runtime.freeMemory()
        return if (totalPoints in MIN_POINTS_FOR_MORE_WORKERS..MAX_POINTS_FOR_MORE_WORKERS &&
            runtime.availableProcessors() >= MAX_WORKERS && heap >= MIN_HEAP_FOR_MORE_WORKERS && used < heap * 3 / 4) {
            MAX_WORKERS
        } else DEFAULT_WORKERS
    }

    private fun groups(
        entries: List<Pair<Long, EditorStroke>>,
        totalPoints: Long,
        workerLimit: Int,
    ): List<List<Pair<Long, EditorStroke>>> = buildList {
        val count = minOf(entries.size, workerLimit)
        var next = 0
        var completedPoints = 0L
        for (index in 1 until count) {
            val start = next
            val target = (totalPoints / count) * index
            val end = entries.size - (count - index)
            do {
                completedPoints += points(entries[next++].second)
            } while (next < end && completedPoints < target)
            add(entries.subList(start, next))
        }
        add(entries.subList(next, entries.size))
    }

    private fun points(stroke: EditorStroke): Long = stroke.inkOrNull?.inputs?.size?.toLong() ?: 1L
}
