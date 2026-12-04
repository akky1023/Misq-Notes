package jp.handwriting.note.editor

import net.neomenia.misqnotes.drawing.InkStrokeRenderer
import net.neomenia.misqnotes.drawing.LocalStrokeGeometry
import net.neomenia.misqnotes.drawing.WorldPoint
import android.graphics.*
import android.os.SystemClock
import android.util.Log
import androidx.ink.strokes.Stroke
import androidx.core.graphics.withSave
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.*
import jp.handwriting.note.storage.ContentHash
import jp.handwriting.note.storage.ImmutableNoteStore
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.floor

/** Screen-resolution pixels, rather than replayed vector commands, for completed ink only. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class StrokeTileCache(
    private val invalidate: () -> Unit,
    private val maxBytes: Long = defaultMaxBytes(),
) {
    init { require(maxBytes >= 8L * 1024 * 1024) }
    companion object {
        internal const val SIZE = 256
        internal const val PAD = 2
        internal const val MAX_REOPEN_STROKES = 4096

        /** Only strokes restored from verified bodies may identify saved pixels. */
        internal fun visibleContentId(entries: List<Pair<Long, EditorStroke>>): String? =
            contentId(entries, { it.first }, { it.second.storageId }, { it.second.verifiedBodyHash })

        internal fun verifiedContentId(records: List<ImmutableNoteStore.VerifiedStroke>): String? =
            contentId(records, { it.ref.id }, { it.ref.storageId }, { it.bodyHash })

        private inline fun <T> contentId(entries: List<T>, id: (T) -> Long, storageId: (T) -> String, hash: (T) -> String?): String? {
            if (entries.size !in 1..MAX_REOPEN_STROKES) return null
            val digest = MessageDigest.getInstance("SHA-256")
            val idBytes = ByteBuffer.allocate(Long.SIZE_BYTES)
            var previousId = 0L
            for (entry in entries) {
                val strokeId = id(entry)
                val storedId = storageId(entry)
                val bodyHash = hash(entry) ?: return null
                if (strokeId <= previousId || storedId.length != 36 || bodyHash.length != 64) return null
                previousId = strokeId
                // The verified storage ID and body SHA are fixed-length ASCII fields.
                idBytes.putLong(0, strokeId)
                digest.update(idBytes.array())
                digest.update(storedId.toByteArray(Charsets.US_ASCII))
                digest.update(bodyHash.toByteArray(Charsets.US_ASCII))
            }
            return ContentHash.hex(digest.digest())
        }

        private fun defaultMaxBytes(): Long = minOf(80L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 3)

        internal fun previewResolutionFor(position: ViewPosition, width: Int, height: Int): Float =
            resolutionFor(position, width, height, defaultMaxBytes())

        private fun resolutionFor(position: ViewPosition, width: Int, height: Int, maxBytes: Long): Float {
            val scale = width / Viewport.WIDTH * position.zoom
            fun estimate(factor: Double) = (width * factor + 2 * SIZE) * (height * factor + 2 * SIZE) * 4
            if (estimate(1.0) <= maxBytes * .75) return scale
            var low = 0.0; var high = 1.0
            repeat(20) {
                val middle = (low + high) / 2
                if (estimate(middle) <= maxBytes * .75) low = middle else high = middle
            }
            return scale * low.toFloat()
        }

        private inline fun Canvas.drawClippedTile(bitmap: Bitmap, left: Float, top: Float, right: Float, bottom: Float,
            border: Float, paint: Paint, drawOver: Canvas.() -> Unit = {}) {
            withSave {
                clipRect(left, top, right, bottom)
                drawBitmap(bitmap, null, RectF(left - border, top - border, right + border, bottom + border), paint)
                drawOver()
            }
        }
    }
    private data class Key(val x: Int, val y: Int)
    private data class Item(val id: Long, val stroke: EditorStroke, val selected: Boolean,
        val dx: Float, val dy: Float, val factor: Float)
    private data class Tile(val bitmap: Bitmap, val items: List<Item>)
    internal data class StrokeIdentity(val id: Long, val storageId: String)
    internal data class ClosedTile(val x: Int, val y: Int, val bitmap: Bitmap, val strokes: List<StrokeIdentity>)
    internal class ClosedTiles(
        val noteId: String, val revision: String, val position: ViewPosition, val width: Int, val height: Int,
        val resolution: Float, val strokes: List<StrokeIdentity>, val tiles: List<ClosedTile>,
    ) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        /** Draw only the saved ink. The caller owns the paper and the viewport dimension check. */
        fun draw(canvas: Canvas) {
            val scale = width / Viewport.WIDTH * position.zoom
            val cell = SIZE / resolution
            val border = PAD * scale / resolution
            for (tile in tiles) {
                val left = (tile.x * cell - position.left) * scale
                val top = (tile.y * cell - position.top) * scale
                val right = ((tile.x + 1) * cell - position.left) * scale
                val bottom = ((tile.y + 1) * cell - position.top) * scale
                canvas.drawClippedTile(tile.bitmap, left, top, right, bottom, border, paint)
            }
        }
    }
    internal sealed interface CompletedTiles
    private class StoredTiles(
        val noteId: String, val resolution: Float, val bytes: Long,
        var tiles: LinkedHashMap<Key, Tile>?,
    ) : CompletedTiles
    private data class Pending(val items: List<Item>, val token: Long, val job: Job)
    private var tiles = LinkedHashMap<Key, Tile>(16, .75f, true)
    private val pending = mutableMapOf<Key, Pending>()
    private val failed = mutableMapOf<Key, List<Item>>()
    private var scope: CoroutineScope? = null
    private var worker: InkStrokeRenderer.LocalRenderer? = null
    private var epoch = 0L
    private var token = 0L
    private var resolution = 0f
    private var wantedResolution = 0f
    private var resolutionChangedAt = 0L
    private var activeNoteId: String? = null
    private var disabled = false
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    internal var bytes = 0L; private set
    internal var rasterizedTiles = 0; private set
    internal var appendedStrokes = 0; private set
    internal var reusedInitialGeometry = 0; private set
    internal var fallbackTiles = 0; private set
    internal var needsRefinement = false; private set
    internal val pendingCount get() = pending.size
    internal val isReady get() = tiles.isNotEmpty() && pending.isEmpty() && fallbackTiles == 0 && !needsRefinement

    fun clear() {
        epoch++
        pending.values.forEach { it.job.cancel() }; pending.clear(); failed.clear()
        // RenderThread may still reference these pixels in the preceding display list.
        // Drop ownership, rather than recycling bitmaps that the GPU could still be reading.
        tiles.clear(); bytes = 0; resolution = 0f; wantedResolution = 0f; disabled = false
        needsRefinement = false
    }
    fun close() { clear(); scope?.cancel(); scope = null; worker = null }

    fun detachCompletedTiles(noteId: String?): CompletedTiles? {
        val completed = if (noteId != null && activeNoteId == noteId && tiles.isNotEmpty()) {
            StoredTiles(noteId, resolution, bytes, tiles).also { tiles = LinkedHashMap(16, .75f, true) }
        } else null
        close()
        return completed
    }

    fun captureForReopen(noteId: String, revision: String, position: ViewPosition, width: Int, height: Int,
        entries: List<Pair<Long, EditorStroke>>): ClosedTiles? {
        if (activeNoteId != noteId || !isReady) return null
        val scale = width / Viewport.WIDTH * position.zoom
        val cell = SIZE / resolution
        val left = floor(position.left / cell).toInt()
        val right = floor((position.left + width / scale) / cell).toInt()
        val top = floor(position.top / cell).toInt()
        val bottom = floor((position.top + height / scale) / cell).toInt()
        val captured = tiles.filterKeys { it.x in left..right && it.y in top..bottom }
        val budget = minOf(16L * 1024 * 1024, maxBytes / 4)
        if (captured.isEmpty() || captured.values.sumOf { it.bitmap.allocationByteCount.toLong() } > budget ||
            captured.values.any { tile -> tile.items.any { it.selected } }) return null
        return ClosedTiles(noteId, revision, position, width, height, resolution,
            entries.map { (id, stroke) -> StrokeIdentity(id, stroke.storageId) }, captured.map { (key, tile) ->
                ClosedTile(key.x, key.y, tile.bitmap, tile.items.map { StrokeIdentity(it.id, it.stroke.storageId) })
            })
    }

    fun restoreAfterReopen(snapshot: ClosedTiles?, noteId: String?, revision: String?, position: ViewPosition,
        width: Int, height: Int, entries: List<Pair<Long, EditorStroke>>): Boolean {
        val saved = snapshot ?: return false
        if (saved.noteId != noteId || saved.revision != revision || saved.position != position ||
            saved.width != width || saved.height != height || saved.strokes.size != entries.size) return false
        if (!entries.indices.all { i ->
            val (id, stroke) = entries[i]
            saved.strokes[i].id == id && saved.strokes[i].storageId == stroke.storageId
        }) return false
        val strokesById = entries.toMap()
        val rebound = saved.tiles.associate { tile ->
            val items = tile.strokes.map { key ->
                val stroke = strokesById[key.id] ?: return false
                if (key.storageId != stroke.storageId) return false
                Item(key.id, stroke, false, 0f, 0f, 1f)
            }
            Key(tile.x, tile.y) to Tile(tile.bitmap, items)
        }
        close()
        activeNoteId = noteId
        tiles.putAll(rebound)
        resolution = saved.resolution
        bytes = rebound.values.sumOf { it.bitmap.allocationByteCount.toLong() }
        return true
    }

    fun draw(canvas: Canvas, entries: List<Pair<Long, EditorStroke>>, position: ViewPosition,
        width: Int, height: Int, offset: WorldPoint, selected: (EditorStroke) -> Boolean,
        selectionScale: Float, gestureActive: Boolean, noteId: String? = null, completed: CompletedTiles? = null,
        preparedGeometry: Map<Stroke, LocalStrokeGeometry> = emptyMap(),
        drawStroke: (Canvas, EditorStroke, Boolean) -> Unit,
        fallback: (Canvas) -> Unit) {
        if (activeNoteId != noteId) {
            clear()
            activeNoteId = noteId
        }
        if (disabled || width <= 0 || height <= 0) {
            fallback(canvas); return
        }
        val scale = width / Viewport.WIDTH * position.zoom
        val desired = resolutionFor(position, width, height)
        val now = SystemClock.uptimeMillis()
        val saved = completed as? StoredTiles
        if (tiles.isEmpty() && saved != null && saved.noteId == noteId &&
            saved.resolution == desired && saved.bytes <= maxBytes) {
            saved.tiles?.let { restored ->
                saved.tiles = null
                tiles = restored
                bytes = saved.bytes
                resolution = desired
            }
        }
        if (wantedResolution != desired) { wantedResolution = desired; resolutionChangedAt = now }
        val currentEstimate = if (resolution == 0f) Double.MAX_VALUE else
            (width * resolution / scale + 2.0 * SIZE) * (height * resolution / scale + 2.0 * SIZE) * 4
        if (resolution == 0f || currentEstimate > maxBytes * .9 ||
            (!gestureActive && now - resolutionChangedAt >= 150 && resolution != desired)) {
            clear(); resolution = desired; wantedResolution = desired; resolutionChangedAt = now
        }
        needsRefinement = resolution != desired
        val cell = SIZE / resolution
        val firstX = floor(position.left / cell).toInt()
        val lastX = floor((position.left + width / scale) / cell).toInt()
        val firstY = floor(position.top / cell).toInt()
        val lastY = floor((position.top + height / scale) / cell).toInt()
        val contents = linkedMapOf<Key, MutableList<Item>>()
        for (y in firstY..lastY) for (x in firstX..lastX) contents[Key(x,y)] = mutableListOf()
        val margin = PAD / resolution
        for ((id, stroke) in entries) {
            val isSelected = selected(stroke)
            val dx = if (isSelected) offset.x else 0f; val dy = if (isSelected) offset.y else 0f
            val factor = if (isSelected && stroke.image != null) selectionScale else 1f
            val b = stroke.bounds ?: continue
            val left = b.xMin + dx; val top = b.yMin + dy
            val right = left + (b.xMax-b.xMin)*factor; val bottom = top + (b.yMax-b.yMin)*factor
            val x0 = maxOf(firstX, floor((left-margin)/cell).toInt())
            val x1 = minOf(lastX, floor((right+margin)/cell).toInt())
            val y0 = maxOf(firstY, floor((top-margin)/cell).toInt())
            val y1 = minOf(lastY, floor((bottom+margin)/cell).toInt())
            val item = Item(id, stroke, isSelected, dx, dy, factor)
            for (y in y0..y1) for (x in x0..x1) contents.getValue(Key(x,y)).add(item)
        }
        // Cancel obsolete work before it can replace a newer edit or repopulate an old viewport.
        pending.entries.toList().forEach { (key, value) ->
            if (contents[key] != value.items) { value.job.cancel(); pending.remove(key) }
        }
        failed.entries.removeAll { (key, value) -> contents[key] != value }
        fallbackTiles = 0
        val missing = Path()
        for ((key, items) in contents) {
            val left = (key.x * cell - position.left) * scale
            val top = (key.y * cell - position.top) * scale
            val right = ((key.x+1) * cell - position.left) * scale
            val bottom = ((key.y+1) * cell - position.top) * scale
            if (items.isEmpty()) { remove(key); continue }
            val tile = tiles[key]
            val unchanged = tile?.items == items
            val appendFrom = tile?.items?.takeIf { previous ->
                previous.size < items.size && previous.indices.all { previous[it] == items[it] }
            }?.size
            // The tile already contains the unchanged prefix in drawing order. While the
            // worker updates it, composite just the new entries over those pixels.
            val overlayFrom = appendFrom?.takeIf { resolution == scale }
            if (tile != null && (unchanged || overlayFrom != null)) {
                val border = PAD * scale / resolution
                canvas.drawClippedTile(tile.bitmap, left, top, right, bottom, border, paint) {
                    if (overlayFrom != null) {
                        for (i in overlayFrom until items.size) {
                            val item = items[i]
                            drawStroke(this, item.stroke, item.selected)
                        }
                    }
                }
            } else {
                missing.addRect(left, top, right, bottom, Path.Direction.CW); fallbackTiles++
            }
            if (!unchanged && pending[key]?.items != items && failed[key] != items) {
                schedule(key, items.toList(), tile, appendFrom, preparedGeometry)
            }
        }
        if (fallbackTiles != 0) canvas.withSave { clipPath(missing); fallback(this) }
    }

    fun resolutionFor(position: ViewPosition, width: Int, height: Int): Float =
        resolutionFor(position, width, height, maxBytes)

    private fun remove(key: Key) { tiles.remove(key)?.let { bytes -= it.bitmap.allocationByteCount } }

    private fun schedule(key: Key, items: List<Item>, previous: Tile?, appendFrom: Int?, preparedGeometry: Map<Stroke, LocalStrokeGeometry>) {
        val targetScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)).also { scope = it }
        val renderer = worker ?: InkStrokeRenderer.createForDisplay().also { worker = it }
        val generation = epoch; val version = ++token; val density = resolution
        val additions = if (appendFrom == null) items else items.subList(appendFrom, items.size)
        // Each job owns only the prepared shapes it needs. The viewport drops the full map after handoff.
        val prepared = if (preparedGeometry.isEmpty()) null else additions.map { item ->
            item.stroke.inkOrNull?.let(preparedGeometry::get)
        }
        val job = targetScope.launch(start = CoroutineStart.LAZY) {
            try {
                val bitmap = createBitmap(SIZE+PAD*2, SIZE+PAD*2)
                val target = Canvas(bitmap)
                if (appendFrom != null) target.drawBitmap(checkNotNull(previous).bitmap, 0f, 0f, null)
                val matrix = Matrix().apply { setValues(floatArrayOf(density,0f,PAD-key.x*SIZE.toFloat(),
                    0f,density,PAD-key.y*SIZE.toFloat(),0f,0f,1f)) }
                var reused = 0
                for ((index, item) in additions.withIndex()) {
                    ensureActive()
                    target.withSave {
                        concat(matrix)
                        if (item.selected) translate(item.dx,item.dy)
                        val image = item.stroke.image
                        if (image != null) EmbeddedImages.draw(this, image.resized(item.factor))
                        else {
                            val geometry = prepared?.get(index)
                            if (geometry == null) renderer.draw(this, item.stroke.ink, matrix)
                            else {
                                renderer.drawPrepared(this, geometry, matrix)
                                reused++
                            }
                        }
                    }
                }
                ensureActive()
                withContext(Dispatchers.Main.immediate) {
                    if (generation == epoch && pending[key]?.token == version) {
                        pending.remove(key); remove(key)
                        tiles[key] = Tile(bitmap, items); bytes += bitmap.allocationByteCount
                        rasterizedTiles++; if (appendFrom != null) appendedStrokes += additions.size
                        reusedInitialGeometry += reused
                        while (bytes > maxBytes && tiles.isNotEmpty()) remove(tiles.keys.first())
                        invalidate()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: OutOfMemoryError) {
                withContext(Dispatchers.Main.immediate) {
                    if (generation == epoch) { clear(); disabled = true; invalidate() }
                }
                Log.w("StrokeTileCache", "Pixel cache unavailable; retaining vector drawing", e)
            } catch (e: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    if (generation == epoch && pending[key]?.token == version) {
                        pending.remove(key); failed[key] = items; invalidate()
                    }
                }
                Log.w("StrokeTileCache", "Tile preparation failed; retaining vector drawing", e)
            }
        }
        pending[key] = Pending(items, version, job); job.start()
    }
}
