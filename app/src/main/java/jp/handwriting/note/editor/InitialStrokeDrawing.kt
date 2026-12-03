package jp.handwriting.note.editor

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Picture
import androidx.ink.strokes.Stroke
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import net.neomenia.misqnotes.drawing.InkStrokeRenderer
import net.neomenia.misqnotes.drawing.LocalStrokeGeometry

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
    internal val geometryBudget = minOf(16L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16)

    class Recording internal constructor(
        val pictures: List<Picture>,
        val geometry: Map<Stroke, LocalStrokeGeometry>,
    )
    private data class GroupRecording(val pictures: List<Picture>, val geometry: Map<Stroke, LocalStrokeGeometry>)

    fun needsPreparation(entries: List<Pair<Long, EditorStroke>>): Boolean =
        entries.sumOf { it.second.inkOrNull?.inputs?.size?.toLong() ?: 0L } >= MIN_POINTS

    suspend fun record(
        entries: List<Pair<Long, EditorStroke>>,
        width: Int,
        height: Int,
        transform: Matrix,
        workerLimit: Int? = null,
        maxGeometryBytes: Long = geometryBudget,
        previousGeometry: Map<Stroke, LocalStrokeGeometry> = emptyMap(),
        onPrefix: ((Picture) -> Unit)? = null,
    ): Recording = coroutineScope {
        require(workerLimit == null || workerLimit == DEFAULT_WORKERS || workerLimit == MAX_WORKERS)
        require(maxGeometryBytes in 0..geometryBudget)
        val totalPoints = entries.sumOf { points(it.second) }
        val limit = workerLimit ?: recommendedWorkers(totalPoints)
        val groups = groups(entries, totalPoints, limit)
        val groupBudget = maxGeometryBytes / groups.size
        val recorded = groups.mapIndexed { index, group -> async(workers) {
            val renderer = InkStrokeRenderer.createForDisplay().apply { retainVisible(emptyList()) }
            val matrix = Matrix(transform)
            val prepared = IdentityHashMap<Stroke, LocalStrokeGeometry>()
            var bytes = 0L
            fun recordPicture(strokes: List<Pair<Long, EditorStroke>>): Picture {
                val drawing = Picture()
                val canvas = drawing.beginRecording(width, height)
                try {
                    canvas.concat(matrix)
                    for ((_, entry) in strokes) {
                        ensureActive()
                        val image = entry.image
                        if (image != null) EmbeddedImages.draw(canvas, image)
                        else {
                            val stroke = entry.ink
                            val geometry = prepared[stroke] ?: previousGeometry[stroke] ?: renderer.geometry(stroke)
                            renderer.drawPrepared(canvas, geometry, matrix)
                            if (bytes < groupBudget && stroke !in prepared) {
                                val weight = geometryBytes(geometry)
                                if (weight <= groupBudget - bytes) {
                                    prepared[stroke] = geometry
                                    bytes += weight
                                }
                            }
                        }
                    }
                } finally { drawing.endRecording() }
                return drawing
            }
            val pictures = if (index == 0 && entries.size > 1 && onPrefix != null) {
                val prefix = recordPicture(group.subList(0, 1))
                onPrefix(prefix)
                if (group.size == 1) listOf(prefix) else listOf(prefix, recordPicture(group.subList(1, group.size)))
            } else listOf(recordPicture(group))
            GroupRecording(pictures, prepared)
        } }.awaitAll()
        val prepared = IdentityHashMap<Stroke, LocalStrokeGeometry>()
        recorded.forEach { prepared.putAll(it.geometry) }
        Recording(recorded.flatMap { it.pictures }, Collections.unmodifiableMap(prepared))
    }

    fun draw(canvas: Canvas, pictures: List<Picture>) {
        pictures.forEach(canvas::drawPicture)
    }

    // Include packed vertex/index buffers, input coordinates and a reserve for object metadata.
    // This bounds the additional retained geometry, independently of the bitmap cache's budget.
    @SuppressLint("RestrictedApi")
    private fun geometryBytes(geometry: LocalStrokeGeometry): Long {
        val stroke = geometry.stroke
        val shape = stroke.shape
        var bytes = 2048L + stroke.inputs.size * 32L
        for (group in 0 until shape.getRenderGroupCount()) for (mesh in shape.renderGroupMeshes(group)) {
            bytes += 256L + mesh.rawVertexData.capacity() + mesh.rawTriangleIndexData.capacity() * 2L
        }
        return bytes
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
