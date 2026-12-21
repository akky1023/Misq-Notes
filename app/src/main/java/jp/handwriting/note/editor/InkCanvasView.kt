package jp.handwriting.note.editor

import net.neomenia.misqnotes.drawing.HoldLine
import net.neomenia.misqnotes.drawing.InkStrokeRenderer
import net.neomenia.misqnotes.drawing.LiveInk
import net.neomenia.misqnotes.drawing.LocalStrokeGeometry
import net.neomenia.misqnotes.drawing.WorldPoint
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.DashPathEffect
import android.graphics.RectF
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.Toast
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import java.lang.ref.WeakReference
import kotlin.math.hypot
import kotlinx.coroutines.*

class InkCanvasView(
    context: Context,
    private val model: EditorViewModel,
    renderAppendLimit: Int = StrokeRenderCache.APPEND_SIZE,
    private val useTileCache: Boolean = true,
    private val prepareInitialInk: Boolean = true,
    private val onInitialInkPreparing: (Boolean) -> Unit = {},
    private val onCanvasMenu: (CanvasMenuRequest?) -> Unit = {},
) : FrameLayout(context) {
    private val strokeToView = Matrix()
    private val viewToStroke = Matrix()
    private var scale = 1f
    private val renderer = InkStrokeRenderer.createForDisplay()
    // Recoloring a shared mesh for the flash must not modify resources in completed display lists.
    private val flashRenderer = InkStrokeRenderer.create()
    private val strokeCache = StrokeRenderCache(renderAppendLimit)
    private val tileCache by lazy { StrokeTileCache({ completed.postInvalidateOnAnimation() }) }
    internal val hasCompleteTileFrame get() = useTileCache && tileCache.isReady
    internal val reusedInitialGeometryCount get() = tileCache.reusedInitialGeometry
    internal var restoredInitialDiskTiles = false
        private set
    internal var hasCompleteInitialStrokeFrame = false
        private set
    internal var initialInkPreparing = false
        private set
    internal var hasDrawnInitialInkPrefix = false
        private set
    internal val hasVisibleInitialTail get() = visibleInitialTail.isNotEmpty()
    @androidx.annotation.VisibleForTesting
    internal var beforeInitialInkPublish: (suspend () -> Unit)? = null
    @androidx.annotation.VisibleForTesting
    internal var initialInkWorkerLimit: Int? = null
    @androidx.annotation.VisibleForTesting
    internal var reuseInitialGeometryForTiles = true
    @androidx.annotation.VisibleForTesting
    internal var useInitialInkPrefix = true
    private var initialInkNoteId: String? = null
    private var initialInkFailed = false
    private var initialInkDiskTried = false
    private var initialInkJob: Job? = null
    private var visibleInitialTail = emptySet<EditorStroke>()
    private var contactTargets: Set<EditorStroke>? = null
    private data class InitialInkViewport(val position: ViewPosition, val width: Int, val height: Int)
    private class InitialInkFrame(val viewport: InitialInkViewport, val entries: List<Pair<Long, EditorStroke>>) {
        var pictures: List<Picture>? = null
        var prefix: Picture? = null
        var closedTiles: StrokeTileCache.ClosedTiles? = null
        var geometry: Map<Stroke, LocalStrokeGeometry> = emptyMap()
        fun takeGeometry(): Map<Stroke, LocalStrokeGeometry> = geometry.also { geometry = emptyMap() }
        fun matches(viewport: InitialInkViewport, visible: List<Pair<Long, EditorStroke>>): Boolean =
            this.viewport == viewport && entries.size <= visible.size && entries.indices.all { entries[it] == visible[it] }
    }
    private var initialInkFrame: InitialInkFrame? = null
    private val refineTiles = Runnable { if (tileCache.needsRefinement) completed.invalidate() }
    private data class RetentionState(val revision: Long, val position: ViewPosition, val width: Int,
        val height: Int, val mode: StrokeCacheMode, val selectionOffset: WorldPoint)
    private var retentionState: RetentionState? = null
    private var retainedStrokes = emptySet<EditorStroke>()
    private var prefetchScope: CoroutineScope? = null
    private var prefetchJob: Job? = null
    private var prefetchPending = emptyList<Stroke>()
    private var prefetchVersion = 0L
    private val starClassifications = java.util.WeakHashMap<EditorStroke, Boolean>()
    private val pendingStarClassifications = mutableSetOf<EditorStroke>()
    private val detectedStars = mutableMapOf<Long, EditorStroke>()
    private var starNoteId: String? = null
    private var starEditRevision = -1L

    private fun classifyVisibleStars(visible: List<Pair<Long, EditorStroke>>) {
        val noteId = model.workspace.value.current?.id ?: return
        val scope = prefetchScope ?: return
        if (starNoteId != noteId) {
            detectedStars.clear()
            starNoteId = noteId
        }
        val pending = mutableListOf<Pair<Long, EditorStroke>>()
        visible.forEach { entry ->
            when (starClassifications[entry.second]) {
                true -> detectedStars[entry.first] = entry.second
                false -> detectedStars.remove(entry.first)
                null -> {
                    detectedStars.remove(entry.first)
                    if (pendingStarClassifications.add(entry.second)) pending.add(entry)
                }
            }
        }
        if (pending.isEmpty()) return
        scope.launch {
            try {
                val results = withContext(Dispatchers.Default) {
                    pending.map { entry ->
                        ensureActive()
                        val ink = entry.second.inkOrNull
                        val star = ink != null && SingleStrokeStar.matches(ink.inputs)
                        entry to star
                    }
                }
                if (model.workspace.value.current?.id == noteId) {
                    val current = model.edits.indexedSnapshot()
                    results.forEach { (entry, star) ->
                        starClassifications[entry.second] = star
                        if (star && current.value(entry.first) === entry.second) detectedStars[entry.first] = entry.second
                    }
                    completed.invalidate()
                }
            } finally { pending.forEach { pendingStarClassifications.remove(it.second) } }
        }
    }
    private data class MarkFlash(val source: EditorStroke, val orange: Stroke, val noteId: String, val startedAt: Long)
    private val markFlashes = mutableListOf<MarkFlash>()

    /** Only newly completed pen contacts flash; restoring, undo and preview navigation do not. */
    private fun flashIfStar(source: EditorStroke) {
        val noteId = model.workspace.value.current?.id ?: return
        val stroke = source.inkOrNull ?: return
        prefetchScope?.launch {
            val orange = withContext(Dispatchers.Default) {
                if (!SingleStrokeStar.matches(stroke.inputs)) null
                else stroke.copy(stroke.brush.copyWithColorIntArgb(0xFFFF9800.toInt()))
            } ?: return@launch
            if (addMarkFlash(source, orange, noteId)) starClassifications[source] = true
        }
    }

    /** Flashes a newly recognized underline mark with the same orange effect as a star. */
    private fun flashMark(source: EditorStroke) {
        val noteId = model.workspace.value.current?.id ?: return
        val stroke = source.inkOrNull ?: return
        prefetchScope?.launch {
            val orange = withContext(Dispatchers.Default) {
                stroke.copy(stroke.brush.copyWithColorIntArgb(0xFFFF9800.toInt()))
            }
            addMarkFlash(source, orange, noteId)
        }
    }

    private fun addMarkFlash(source: EditorStroke, orange: Stroke, noteId: String): Boolean {
        if (!isAttachedToWindow || model.workspace.value.current?.id != noteId ||
            model.visibleStrokeEntries().none { it.second === source }) return false
        if (markFlashes.none { it.source === source }) {
            markFlashes.add(MarkFlash(source, orange, noteId, SystemClock.uptimeMillis()))
        }
        completed.invalidate()
        postInvalidateOnAnimation()
        return true
    }

    private fun drawMarkFlashes(canvas: Canvas) {
        if (markFlashes.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val visible = model.visibleStrokeEntries().mapTo(mutableSetOf()) { it.second }
        markFlashes.removeAll { now - it.startedAt >= 400L || it.noteId != model.workspace.value.current?.id || it.source !in visible }
        for (flash in markFlashes) {
            val bounds = flash.source.bounds ?: continue
            val elapsed = now - flash.startedAt
            val alpha = if (elapsed < 80L) 255 else ((400L - elapsed) * 255 / 320L).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.concat(strokeToView)
            // A small layer fades only this stroke, retaining its actual pressure-sensitive shape.
            canvas.saveLayerAlpha(bounds.xMin - 2f, bounds.yMin - 2f, bounds.xMax + 2f, bounds.yMax + 2f, alpha)
            flashRenderer.draw(canvas, flash.orange, strokeToView)
            canvas.restore()
            canvas.restore()
        }
        if (markFlashes.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun updateRetention(visible: List<Pair<Long, EditorStroke>>) {
        val mode = model.library.value.value.strokeCache
        val position = model.viewport.position
        // A nearby snapshot spans three screens. Reuse it within a quarter-screen
        // vertical cell: every visible stroke is still inside that retained range.
        // Zoom, horizontal movement, edits and resizing continue to invalidate immediately.
        val retainedPosition = if (mode == StrokeCacheMode.NEARBY) {
            val step = ((model.viewport.bottom - position.top) / 4f).coerceAtLeast(.001f)
            position.copy(top = (kotlin.math.floor(position.top.toDouble() / step) * step).toFloat())
        } else position
        val key = RetentionState(model.canvasRevision,
            if (mode == StrokeCacheMode.ALL) ViewPosition() else retainedPosition,
            width, height, mode, model.selectionOffset)
        if (key == retentionState) return
        retentionState = key
        val entries = when (mode) {
            StrokeCacheMode.LIMITED -> visible.takeLast(128)
            StrokeCacheMode.VISIBLE -> visible
            else -> model.cachedStrokeEntries(mode) + visible
        }
        retainedStrokes = entries.map { it.second }.toSet()
        val retainedInk = retainedStrokes.mapNotNull { it.inkOrNull }
        renderer.retainVisible(retainedInk)
        if (mode == StrokeCacheMode.NEARBY || mode == StrokeCacheMode.ALL) {
            val visibleInk = visible.mapNotNull { it.second.inkOrNull }.toSet()
            val center = (model.viewport.position.top + model.viewport.bottom) / 2f
            prefetchPending = retainedStrokes.filter {
                it.inkOrNull != null && it.ink !in visibleInk && renderer.needsPreparation(it.ink)
            }.sortedBy {
                val b = it.bounds
                if (b == null) Float.POSITIVE_INFINITY else kotlin.math.abs((b.yMin + b.yMax) / 2f - center)
            }.map { it.ink }
            prefetchVersion++
            if (prefetchPending.isNotEmpty() && prefetchJob?.isActive != true) prefetchJob = prefetchScope?.launch {
                while (prefetchPending.isNotEmpty()) {
                    val version = prefetchVersion
                    val pending = prefetchPending
                    prefetchPending = emptyList()
                    for (stroke in pending) {
                        // Navigation can use geometry prepared ahead on a worker. Pen contacts
                        // still take priority, and a new viewport replaces stale queued work.
                        model.prefetchIdle.awaitIdle()
                        while (model.edits.busy) delay(50)
                        if (version != prefetchVersion) break
                        model.prefetchIdle.awaitIdle()
                        if (version != prefetchVersion) break
                        withContext(Dispatchers.Default) { renderer.prefetch(stroke) }
                        yield()
                    }
                }
            }
        } else {
            prefetchPending = emptyList(); prefetchVersion++
        }
    }

    private var lastCanvasChange = 0L
    private val compactStrokes: Runnable = Runnable { if (strokeCache.pendingCompaction) completed.invalidate() }
    private val paperBounds = RectF()
    private val defaultPaper = jp.handwriting.note.storage.NotePaper()

    private fun initialInkStatus(preparing: Boolean) {
        if (initialInkPreparing == preparing) return
        initialInkPreparing = preparing
        if (!preparing) visibleInitialTail = emptySet()
        post { if (isAttachedToWindow && initialInkPreparing == preparing) onInitialInkPreparing(preparing) }
    }

    private fun editableInitialTargets(): Set<EditorStroke>? {
        if (initialInkPreparing) {
            val viewport = initialInkFrame?.viewport
            return if (viewport != null && viewport.position == model.viewport.position && viewport.width == width && viewport.height == height)
                visibleInitialTail else emptySet()
        }
        if (!prepareInitialInk || !useTileCache || model.selectionBounds != null) return null
        val noteId = model.workspace.value.current?.id ?: return null
        if (hasCompleteInitialStrokeFrame && initialInkNoteId == noteId) return null
        // A queued contact can reach the view before its first display pass begins.
        return if (InitialStrokeDrawing.needsPreparation(model.visibleStrokeEntries())) emptySet() else null
    }

    private fun clearInitialInkFrame() {
        initialInkJob?.cancel()
        initialInkJob = null
        initialInkFrame = null
        hasDrawnInitialInkPrefix = false
    }

    private fun prepareInitialFrame(noteId: String?, visible: List<Pair<Long, EditorStroke>>, allowPrepare: Boolean): InitialInkFrame? {
        if (initialInkNoteId != noteId) {
            clearInitialInkFrame()
            initialInkNoteId = noteId
            initialInkFailed = false
            initialInkDiskTried = false
            hasCompleteInitialStrokeFrame = false
        }
        val viewport = InitialInkViewport(model.viewport.position, width, height)
        val existing = initialInkFrame
        if (existing != null && existing.matches(viewport, visible) &&
            (existing.closedTiles == null || existing.entries.size == visible.size)) return existing
        clearInitialInkFrame()
        if (!allowPrepare || !prepareInitialInk || noteId == null || hasCompleteInitialStrokeFrame || initialInkFailed ||
            model.selectionBounds != null || !InitialStrokeDrawing.needsPreparation(visible)) {
            initialInkStatus(false)
            return null
        }
        if (fingerStart != null) {
            initialInkStatus(true)
            return null
        }
        val scope = prefetchScope ?: return null
        val request = InitialInkFrame(viewport, visible)
        val matrix = Matrix(strokeToView)
        val previousGeometry = if (reuseInitialGeometryForTiles) model.initialGeometryFor(noteId) else null
        initialInkFrame = request
        initialInkStatus(true)
        initialInkJob = scope.launch {
            try {
                val disk = model.closedTileDisk
                if (!initialInkDiskTried && disk != null && !model.workspace.value.recovered) {
                    initialInkDiskTried = true
                    val revision = StrokeTileCache.visibleContentId(request.entries)
                    if (revision != null) {
                        val resolution = tileCache.resolutionFor(viewport.position, viewport.width, viewport.height)
                        val strokes = request.entries.map { (id, stroke) -> StrokeTileCache.StrokeIdentity(id, stroke.storageId) }
                        val cached = disk.read(noteId, revision, viewport.position, viewport.width, viewport.height, resolution, strokes)
                        if (cached != null && initialInkFrame === request && request.entries == model.visibleStrokeEntries()) {
                            request.closedTiles = cached
                            completed.postInvalidateOnAnimation()
                            return@launch
                        }
                    }
                }
                val budget = if (reuseInitialGeometryForTiles) InitialStrokeDrawing.geometryBudget else 0L
                val publishPrefix: ((Picture) -> Unit)? = if (useInitialInkPrefix) { picture ->
                    scope.launch {
                        if (initialInkFrame === request && request.pictures == null) {
                            request.prefix = picture
                            completed.postInvalidateOnAnimation()
                        }
                    }
                } else null
                val recording = InitialStrokeDrawing.record(request.entries, viewport.width, viewport.height, matrix,
                    initialInkWorkerLimit, budget, previousGeometry = previousGeometry?.strokes.orEmpty(), onPrefix = publishPrefix)
                beforeInitialInkPublish?.invoke()
                if (initialInkFrame !== request) return@launch
                request.pictures = recording.pictures
                request.prefix = null
                request.geometry = recording.geometry
                if (previousGeometry != null && model.onCanvasChange === changeListener)
                    model.retainInitialGeometry(previousGeometry, recording.geometry)
                completed.postInvalidateOnAnimation()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failInitialInk(request, e) }
            catch (e: OutOfMemoryError) { failInitialInk(request, e) }
        }
        return request
    }

    private fun failInitialInk(request: InitialInkFrame, error: Throwable) {
        if (initialInkFrame !== request) return
        android.util.Log.w("InkCanvasView", "Initial stroke preparation failed; using vector drawing", error)
        initialInkFailed = true
        initialInkFrame = null
        initialInkStatus(false)
        completed.postInvalidateOnAnimation()
    }

    private val completed: View = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            // Finger panning also draws this view without going through changeListener.
            // Compare later navigation with the frame actually drawn, not the last notification.
            completedState = currentCompletedState()
            hasDrawnInitialInkPrefix = false
            canvas.save()
            canvas.concat(strokeToView)
            paperBounds.set(model.viewport.position.left, model.viewport.position.top, model.viewport.right, model.viewport.bottom)
            PaperRenderer.draw(canvas, model.workspace.value.current?.paper ?: defaultPaper, paperBounds, scale)
            canvas.restore()
            val compact = !useTileCache && pointerId == null && fingerStart == null && !model.ui.value.busy && SystemClock.uptimeMillis() - lastCanvasChange >= 500
            val visible = model.visibleStrokeEntries()
            val cacheOwner = useTileCache && model.onCanvasChange === changeListener
            val detachedTiles = if (cacheOwner) {
                model.detachedStrokeTiles.also { model.detachedStrokeTiles = null }
            } else null
            val noteId = model.workspace.value.current?.id
            val retainedGeometry = if (cacheOwner && reuseInitialGeometryForTiles && noteId != null) {
                model.initialGeometryFor(noteId)?.strokes.orEmpty()
            } else emptyMap()
            val closed = if (noteId != null && cacheOwner && model.selectionBounds == null && !model.workspace.value.recovered) {
                model.takeClosedStrokeTiles()
            } else null
            val openingTiles = if (noteId != null && cacheOwner && !model.workspace.value.recovered) {
                model.openingDiskTiles.also { model.openingDiskTiles = null }
            } else null
            val revision = if (closed != null || openingTiles != null) StrokeTileCache.visibleContentId(visible) else null
            val openingRestored = openingTiles != null && model.selectionBounds == null && tileCache.restoreAfterReopen(
                openingTiles, noteId, revision, model.viewport.position, width, height, visible)
            if (openingRestored) restoredInitialDiskTiles = true
            val restored = openingRestored || (closed != null && tileCache.restoreAfterReopen(
                closed, noteId, revision, model.viewport.position, width, height, visible))
            val initial = prepareInitialFrame(noteId, visible, useTileCache && canvas.isHardwareAccelerated && detachedTiles == null && !restored)
            fun drawStroke(target: Canvas, entry: EditorStroke, selected: Boolean) {
                target.save()
                target.concat(strokeToView)
                if (selected) target.translate(model.selectionOffset.x, model.selectionOffset.y)
                if (entry.image != null) EmbeddedImages.draw(target, if (selected) entry.image.resized(model.selectionScale) else entry.image)
                else {
                    val stroke = entry.ink
                    val prepared = retainedGeometry[stroke]
                    if (prepared == null) renderer.draw(target, stroke, strokeToView)
                    else renderer.drawPrepared(target, prepared, strokeToView)
                }
                target.restore()
            }
            fun drawTail(target: Canvas, frame: InitialInkFrame) {
                for (i in frame.entries.size until visible.size) {
                    val entry = visible[i].second
                    drawStroke(target, entry, model.isSelected(entry))
                }
            }
            val pictures = initial?.pictures
            val diskRestored = initial?.closedTiles?.let { cached ->
                initial.closedTiles = null
                tileCache.restoreAfterReopen(cached, noteId, StrokeTileCache.visibleContentId(visible),
                    model.viewport.position, width, height, visible)
            } == true
            if (diskRestored) restoredInitialDiskTiles = true
            if (initialInkPreparing && pictures == null && !diskRestored) {
                // If a cached frame was invalidated between verification and drawing, rebuild it off-thread.
                if (initial != null && initialInkJob?.isCompleted == true) {
                    clearInitialInkFrame()
                    completed.postInvalidateOnAnimation()
                }
                initial?.prefix?.takeIf { initialInkFrame === initial }?.let { prefix ->
                    canvas.drawPicture(prefix)
                    hasDrawnInitialInkPrefix = true
                }
                if (initial != null) drawTail(canvas, initial)
                visibleInitialTail = if (initial == null) emptySet() else buildSet {
                    for (i in initial.entries.size until visible.size) add(visible[i].second)
                }
                return
            }
            classifyVisibleStars(visible)
            updateRetention(visible)
            fun drawVectors(targetCanvas: Canvas) {
                if (initial != null && pictures != null) {
                    InitialStrokeDrawing.draw(targetCanvas, pictures)
                    drawTail(targetCanvas, initial)
                } else {
                    strokeCache.draw(targetCanvas, visible, model.viewport.position,
                        width, height, model.selectionOffset, model::isSelected, compact, retainedStrokes, model.selectionScale,
                        starIds = detectedStars.keys, drawStroke = ::drawStroke)
                }
            }
            if (useTileCache) {
                val preparedGeometry = if (reuseInitialGeometryForTiles) {
                    initial?.takeGeometry()?.takeIf { it.isNotEmpty() }
                        ?: retainedGeometry
                } else emptyMap()
                tileCache.draw(canvas, visible, model.viewport.position, width, height, model.selectionOffset,
                    model::isSelected, model.selectionScale, fingerStart != null, noteId, detachedTiles,
                    preparedGeometry, ::drawStroke, ::drawVectors)
                completed.removeCallbacks(refineTiles)
                if (tileCache.needsRefinement) completed.postDelayed(refineTiles, 160)
                if (tileCache.isReady) clearInitialInkFrame()
            } else drawVectors(canvas)
            hasCompleteInitialStrokeFrame = true
            initialInkStatus(false)
            if (compact && strokeCache.pendingCompaction) postOnAnimation(compactStrokes)
        }
    }
    private val liveInk = LiveInk(this) { operation, stroke ->
        val source = model.resolveCompletedStroke(operation, stroke, onUnderlineMarked = ::flashMark)
        flashIfStar(source)
        // Transfer both layers in the same UI loop to avoid gaps or double drawing.
        completed.invalidate()
    }
    private val ink get() = liveInk.view
    private var pointerId: Int? = null
    private var activeDevice: Int? = null
    private var holdLine: HoldLine? = null
    private var linePreview: Stroke? = null
    private var linePressure = StrokeInput.NO_PRESSURE
    private val anglePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 16f, resources.displayMetrics)
        color = Color.WHITE
    }
    private val angleBackground = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDD263238.toInt() }
    private val holdLineTimer = Runnable {
        val line = holdLine
        val brush = liveInk.activeBrush
        if (line != null && brush != null && line.activate(SystemClock.uptimeMillis())) {
            linePressure = liveInk.lastPressure
            liveInk.hideActiveStroke()
            updateLinePreview(brush)
        }
    }

    private fun sampleHoldLine(event: MotionEvent, index: Int) {
        val line = holdLine ?: return
        for (h in 0..event.historySize) {
            val historical = h < event.historySize
            val x = if (historical) event.getHistoricalX(index, h) else event.getX(index)
            val y = if (historical) event.getHistoricalY(index, h) else event.getY(index)
            line.sample(WorldPoint(model.viewport.worldX(x), model.viewport.worldY(y)),
                if (historical) event.getHistoricalEventTime(h) else event.eventTime)
        }
        if (line.active) liveInk.activeBrush?.let(::updateLinePreview)
        else {
            removeCallbacks(holdLineTimer)
            val remaining = HoldLine.HOLD_MS - (SystemClock.uptimeMillis() - line.stationarySince)
            postDelayed(holdLineTimer, remaining.coerceAtLeast(0L))
        }
    }

    private fun updateLinePreview(brush: Brush) {
        val line = holdLine ?: return
        val inputs = MutableStrokeInputBatch()
            .add(InputToolType.STYLUS, line.start.x, line.start.y, 0L, pressure = linePressure)
            .add(InputToolType.STYLUS, line.end.x, line.end.y, 100L, pressure = linePressure)
        linePreview = Stroke(brush, inputs)
        invalidate()
    }
    private var erasing: Long? = null
    private var erasingSelectionDeleted = false
    private var eraseRadius = 10f
    private var lastX = 0f
    private var lastY = 0f
    private var cursor: Pair<Float, Float>? = null
    private var stylusNear = false
    private var fingerDevice: Int? = null
    private var fingerSelectionId: Int? = null
    private var fingerStart: ViewPosition? = null
        set(value) {
            field = value
            model.viewportGestureActive = value != null
        }
    private var fingerFocusX = 0f
    private var fingerFocusY = 0f
    private var fingerSpan = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var longPressPoint: WorldPoint? = null
    private var longPressWorldY = 0f
    private var longPressPointerId = 0
    private var canvasMenuVisible = false
    private var spaceInsertionY: Float? = null
    private var spaceDragStart: Float? = null
    private var spaceDragOffset = 0f
    private data class DeferredTouch(val event: MotionEvent, val deliver: (MotionEvent) -> Unit)
    private var spaceExitTouches: MutableList<DeferredTouch>? = null
    private val spaceHandleRadius = 24f * resources.displayMetrics.density
    private val spaceBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(36, 94, 112)
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val spaceHandleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(36, 94, 112) }
    private val spaceHandleIcon = Paint(spaceBarPaint).apply {
        color = Color.WHITE
        strokeWidth = 2f * resources.displayMetrics.density
    }
    private val spaceHandlePath = Path()

    private fun spaceHandleY() = model.viewport.screenY(checkNotNull(spaceInsertionY) + model.selectionOffset.y)

    private fun hitsSpaceHandle(x: Float, y: Float): Boolean =
        hypot(x - width / 2f, y - spaceHandleY()) <= spaceHandleRadius + 4f * resources.displayMetrics.density

    /** Preserve the first writing/touch gesture while translated strokes are prepared off-thread. */
    fun finishSpaceBeforeTouch(event: MotionEvent, localCoordinates: Boolean = false,
        deliver: (MotionEvent) -> Unit): Boolean {
        spaceExitTouches?.let { it.add(DeferredTouch(MotionEvent.obtain(event), deliver)); return true }
        if (spaceInsertionY == null || event.actionMasked != MotionEvent.ACTION_DOWN) return false
        val i = event.actionIndex
        val tool = event.getToolType(i)
        val location = IntArray(2)
        if (!localCoordinates) getLocationOnScreen(location)
        val x = if (localCoordinates) event.x else event.rawX - location[0]
        val y = if (localCoordinates) event.y else event.rawY - location[1]
        val startsWriting = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
        if (!startsWriting && (tool != MotionEvent.TOOL_TYPE_FINGER || hitsSpaceHandle(x, y))) return false
        val touches = mutableListOf(DeferredTouch(MotionEvent.obtain(event), deliver))
        spaceExitTouches = touches
        spaceInsertionY = null; spaceDragStart = null; fingerDevice = null
        model.commitSelectionMove(clearAfter = true, onFinished = {
            if (spaceExitTouches === touches) {
                spaceExitTouches = null
                touches.forEach { touch ->
                    try { touch.deliver(touch.event) } finally { touch.event.recycle() }
                }
                touches.clear()
            }
        })
        invalidate()
        return true
    }
    private val fingerLongPress = Runnable {
        val point = longPressPoint
        if (point != null && fingerStart != null && !stylusNear && !initialInkPreparing && !model.edits.busy && !model.selectionComputing) {
            val y = longPressWorldY
            val device = fingerDevice
            finishFingerGesture(canceled = true)
            val x = model.viewport.worldX(point.x)
            if (model.selectImportedImage(x, y)) {
                fingerDevice = device; fingerStart = model.viewport.position
                fingerSelectionId = longPressPointerId
                selectionMoving = true; selectionStart = WorldPoint(x, y)
                model.beginSelectionGesture()
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                completed.invalidate(); invalidate()
            } else showCanvasMenu(point, x, y)
        }
    }

    override fun cancelLongPress() {
        super.cancelLongPress()
        removeCallbacks(fingerLongPress)
        longPressPoint = null
    }

    private fun showCanvasMenu(point: WorldPoint, worldX: Float, worldY: Float) {
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        canvasMenuVisible = true
        onCanvasMenu(CanvasMenuRequest(point.x, point.y, worldX, worldY))
    }

    internal fun dismissCanvasMenu() {
        if (!canvasMenuVisible) return
        canvasMenuVisible = false
        onCanvasMenu(null)
    }

    internal fun startSpaceInsertion(y: Float) {
        dismissCanvasMenu()
        model.prepareSpaceInsertion(y) { prepared ->
            if (prepared) {
                spaceInsertionY = y
                Toast.makeText(context, AppMessages.text(R.string.insert_space_drag), Toast.LENGTH_LONG).show()
                invalidate()
            } else Toast.makeText(context, AppMessages.text(R.string.insert_space_empty), Toast.LENGTH_SHORT).show()
        }
    }
    private var lasso: MutableList<WorldPoint>? = null
    private var lassoMode = LassoMode.FREE
    private var selectionMoving = false
    private var imageResizing = false
    private var imagePinching = false
    private var imagePinchSpan = 0f
    private var imagePinchScale = 1f
    private var imagePinchCenter = WorldPoint(0f, 0f)
    private val resizeHandleRadius get() = 12f * resources.displayMetrics.density
    private fun resizeHandle(): WorldPoint? = model.resizableImage?.let { image ->
        WorldPoint(model.viewport.screenX(image.left + image.width * model.selectionScale + model.selectionOffset.x),
            model.viewport.screenY(image.top + image.height * model.selectionScale + model.selectionOffset.y))
    }
    private var selectionStart = WorldPoint(0f, 0f)
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(36, 94, 112); style = Paint.Style.STROKE; strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(8f, 5f), 0f)
    }
    private val selectionFill = Paint().apply { color = Color.argb(24, 36, 94, 112) }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(154, 88, 53); style = Paint.Style.STROKE; strokeWidth = 2f
    }
    private val scrollIndicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun drawScrollIndicators(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val inset = 3f * density
        val thickness = 2f * density
        val paper = model.workspace.value.current?.paper?.color ?: defaultPaper.color
        val brightness = Color.red(paper) * 299 + Color.green(paper) * 587 + Color.blue(paper) * 114
        scrollIndicatorPaint.color = if (brightness < 128000) Color.argb(64, 255, 255, 255) else Color.argb(64, 0, 0, 0)
        val extent = model.viewport.height / model.viewport.scale
        val bottom = maxOf(model.contentBottom + 200f, model.viewport.bottom)
        val maxTop = (bottom - extent).coerceAtLeast(0f)
        if (maxTop > 0f) {
            val track = (height - 2f * inset).coerceAtLeast(0f)
            val thumb = (track * extent / bottom).coerceIn(minOf(24f * density, track), track)
            val top = inset + (track - thumb) * (model.viewport.position.top / maxTop).coerceIn(0f, 1f)
            canvas.drawRoundRect(width - inset - thickness, top, width - inset, top + thumb,
                thickness / 2f, thickness / 2f, scrollIndicatorPaint)
        }
        val maxLeft = Viewport.WIDTH - Viewport.WIDTH / model.viewport.position.zoom
        if (maxLeft > 0f) {
            val track = (width - 2f * inset).coerceAtLeast(0f)
            val thumb = track / model.viewport.position.zoom
            val left = inset + (track - thumb) * (model.viewport.position.left / maxLeft).coerceIn(0f, 1f)
            canvas.drawRoundRect(left, height - inset - thickness, left + thumb, height - inset,
                thickness / 2f, thickness / 2f, scrollIndicatorPaint)
        }
    }
    private data class CompletedState(val revision: Long, val position: ViewPosition, val width: Int, val height: Int,
        val paper: jp.handwriting.note.storage.NotePaper?, val selectionOffset: WorldPoint, val cacheMode: StrokeCacheMode)
    private var completedState: CompletedState? = null
    private fun currentCompletedState() = CompletedState(model.canvasRevision, model.viewport.position, width, height,
        model.workspace.value.current?.paper, model.selectionOffset, model.library.value.value.strokeCache)
    private val changeListener: () -> Unit = {
        if (starEditRevision != model.edits.revision) {
            starEditRevision = model.edits.revision
            val current = model.edits.indexedSnapshot()
            detectedStars.entries.removeAll { (id, stroke) -> current.value(id) !== stroke }
        }
        updateTransforms()
        val state = currentCompletedState()
        if (state != completedState) {
            lastCanvasChange = SystemClock.uptimeMillis()
            completed.invalidate()
            if (!useTileCache) {
                completed.removeCallbacks(compactStrokes)
                completed.postDelayed(compactStrokes, 500)
            }
        }
        invalidate()
    }

    init {
        setBackgroundColor(Color.rgb(250, 249, 244))
        setWillNotDraw(false)
        isFocusable = true
        contentDescription = AppMessages.text(R.string.canvas_description)
        if (Build.VERSION.SDK_INT >= 34) isAutoHandwritingEnabled = false
        addView(completed, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(ink, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Allocate Ink's rendering resources before the first actual pen contact.
        ink.eagerInit()
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        retentionState = null
        model.onCanvasChange = changeListener
        model.captureClosedStrokeTiles = { noteId ->
            if (useTileCache && isAttachedToWindow && completedState == currentCompletedState() && model.selectionBounds == null) {
                val entries = model.visibleStrokeEntries()
                StrokeTileCache.visibleContentId(entries)?.let { revision ->
                    tileCache.captureForReopen(noteId, revision, model.viewport.position, width, height, entries)
                }
            } else null
        }
        completed.invalidate()
    }
    override fun onDetachedFromWindow() {
        settleForPause()
        completed.removeCallbacks(compactStrokes)
        completed.removeCallbacks(refineTiles)
        if (useTileCache && model.onCanvasChange === changeListener) {
            val owner = model
            val detached = tileCache.detachCompletedTiles(owner.workspace.value.current?.id)
            owner.detachedStrokeTiles = detached
            if (detached != null) {
                val reference = WeakReference(detached)
                // Detached tiles are available through View recreation, then released.
                Handler(Looper.getMainLooper()).postDelayed({
                    if (owner.detachedStrokeTiles === reference.get()) owner.detachedStrokeTiles = null
                }, 1000)
            }
        } else tileCache.close()
        clearInitialInkFrame()
        if (initialInkPreparing && model.onCanvasChange === changeListener) onInitialInkPreparing(false)
        initialInkPreparing = false
        visibleInitialTail = emptySet()
        prefetchScope?.cancel(); prefetchScope = null; prefetchJob = null
        prefetchPending = emptyList(); prefetchVersion++
        pendingStarClassifications.clear(); detectedStars.clear(); starClassifications.clear(); starNoteId = null
        markFlashes.clear()
        retentionState = null; retainedStrokes = emptySet()
        strokeCache.clear()
        renderer.clear()
        if (model.onCanvasChange === changeListener) {
            model.onCanvasChange = null
            model.captureClosedStrokeTiles = null
        }
        super.onDetachedFromWindow()
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Ink recreates screen-sized front buffers when its SurfaceView changes size.
        // Keep that backing surface at the window size while the preview boundary moves;
        // the completed canvas and viewport still use the actual editor dimensions.
        val surfaceWidth = maxOf(MeasureSpec.getSize(widthMeasureSpec), rootView.width)
        val surfaceHeight = maxOf(MeasureSpec.getSize(heightMeasureSpec), rootView.height)
        ink.layoutParams.apply {
            width = surfaceWidth
            height = surfaceHeight
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw != 0 && (w != oldw || h != oldh)) cancelGesture()
        ink.clipBounds = Rect(0, 0, w, h)
        model.viewport.size(w.toFloat(), h.toFloat())
        updateTransforms()
        completed.invalidate()
    }
    private fun updateTransforms() {
        scale = model.viewport.scale
        strokeToView.setValues(floatArrayOf(scale, 0f, -model.viewport.position.left * scale,
            0f, scale, -model.viewport.position.top * scale, 0f, 0f, 1f))
        strokeToView.invert(viewToStroke)
        model.updateViewportOverlay()
        invalidate()
    }
    override fun onInterceptTouchEvent(event: MotionEvent) = true
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) model.prefetchIdle.contact(true)
        return try {
            super.dispatchTouchEvent(event).also { handled ->
                if (!handled && event.actionMasked == MotionEvent.ACTION_DOWN) model.prefetchIdle.contact(false)
            }
        } finally {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                model.prefetchIdle.contact(false)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        if (finishSpaceBeforeTouch(event, localCoordinates = true) { onTouchEvent(it) }) return true
        if (event.actionMasked == MotionEvent.ACTION_CANCEL && activeDevice == event.deviceId) {
            cancelGesture(); return true
        }
        val hasStylus = (0 until event.pointerCount).any {
            event.getToolType(it) == MotionEvent.TOOL_TYPE_STYLUS || event.getToolType(it) == MotionEvent.TOOL_TYPE_ERASER
        }
        if (!hasStylus) {
            if (activeDevice == null) fingerEvent(event)
            return true
        }
        if (spaceInsertionY != null) cancelGesture()
        if (canvasMenuVisible) dismissCanvasMenu()
        finishFingerGesture(canceled = true)
        // Some tablets deliver palm and pen as separate devices, both with pointer ID 0.
        if (activeDevice != null && event.deviceId != activeDevice) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN && pointerId != null) cancelGesture()
        liveInk.recordForPrediction(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                if (pointerId == null && event.getToolType(i) in arrayOf(MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER)) {
                    val physicalEraser = event.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
                    // A contact may affect only targets already shown when it started.
                    val effective = model.effectiveTool()
                    val targets = if (physicalEraser || effective == EditorTool.ERASER || effective == EditorTool.LASSO)
                        editableInitialTargets() else null
                    if (targets?.isEmpty() == true) return true
                    requestUnbufferedDispatch(event)
                    val id = event.getPointerId(i)
                    pointerId = id
                    activeDevice = event.deviceId
                    contactTargets = targets
                    if (model.selectionComputing) { resetGesture(); return true }
                    val x = model.viewport.worldX(event.getX(i)); val y = model.viewport.worldY(event.getY(i))
                    val eraserActive = physicalEraser || model.isEraserActive
                    if (eraserActive && model.hasSelection) {
                        if (model.ui.value.busy) { resetGesture(); return true }
                        model.penButton.beginEraserContact()
                        eraseRadius = model.eraserRadius
                        lastX = x; lastY = y
                        if (model.hitsSelection(x, y, eraseRadius)) {
                            model.deleteSelection()
                            performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                            erasingSelectionDeleted = true
                            cursor = lastX to lastY
                            invalidate()
                        } else {
                            erasing = model.edits.beginErase()
                            eraseSamples(event, i)
                        }
                    } else {
                        val moveSelection = model.beginCanvasContact(x, y)
                        val tool = if (moveSelection) EditorTool.LASSO else if (physicalEraser) EditorTool.ERASER else model.effectiveTool()
                        if (tool == EditorTool.LASSO) {
                            if (model.ui.value.busy) { resetGesture(); return true }
                            model.penButton.beginLassoContact()
                            selectionMoving = moveSelection
                            selectionStart = WorldPoint(x, y)
                            if (!selectionMoving) {
                                lassoMode = model.preferences.value.value.lassoMode
                                lasso = mutableListOf(selectionStart)
                            }
                            model.beginSelectionGesture()
                            invalidate()
                        } else if (tool == EditorTool.ERASER) {
                            model.penButton.beginEraserContact()
                            erasing = model.edits.beginErase()
                            eraseRadius = model.eraserRadius
                            lastX = model.viewport.worldX(event.getX(i)); lastY = model.viewport.worldY(event.getY(i))
                            eraseSamples(event, i)
                        } else {
                            val operation = model.edits.reserveStroke()
                            val pressureRange = event.device?.getMotionRange(MotionEvent.AXIS_PRESSURE, event.source)
                            val pressureSupported = pressureRange != null && pressureRange.max > pressureRange.min
                            val brush = model.brushForPressure(pressureSupported)
                            liveInk.start(event, i, brush, viewToStroke, operation, pressureSupported)
                            val prefs = model.preferences.value.value
                            if (prefs.drawShapes) {
                                holdLine = HoldLine(WorldPoint(x, y), scale / resources.displayMetrics.density, prefs.snapShapes, event.eventTime)
                                postDelayed(holdLineTimer, HoldLine.HOLD_MS)
                            }
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val id = pointerId
                val i = id?.let(event::findPointerIndex) ?: -1
                if (i >= 0) {
                    if (liveInk.isDrawing) {
                        sampleHoldLine(event, i)
                        liveInk.add(event, i)
                    }
                    if (erasing != null) eraseSamples(event, i)
                    else if (erasingSelectionDeleted) {
                        cursor = model.viewport.worldX(event.getX(i)) to model.viewport.worldY(event.getY(i))
                        postInvalidateOnAnimation()
                    }
                    if (lasso != null || selectionMoving) selectionSamples(event, i)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                if (event.getPointerId(i) == pointerId) {
                    if (event.flags and MotionEvent.FLAG_CANCELED != 0) cancelGesture()
                    else {
                        if (liveInk.isDrawing) {
                            sampleHoldLine(event, i)
                            if (holdLine?.active == true) {
                                liveInk.cancelActiveStroke()?.let { operation ->
                                    linePreview?.let { model.resolveCompletedStroke(operation, it, onUnderlineMarked = ::flashMark) }
                                        ?: model.edits.cancelStroke(operation)
                                }
                                completed.invalidate()
                            } else liveInk.finish(event, i)
                        }
                        if (erasing != null) eraseSamples(event, i)
                    else if (erasingSelectionDeleted) {
                        cursor = model.viewport.worldX(event.getX(i)) to model.viewport.worldY(event.getY(i))
                        postInvalidateOnAnimation()
                    }
                        if (lasso != null || selectionMoving) selectionSamples(event, i)
                        lasso?.let { model.selectLasso(it.toList(), contactTargets) }
                        if (selectionMoving) model.commitSelectionMove()
                        erasing?.let {
                            model.edits.endErase(it)
                            if (model.hasSelection) model.clearSelection()
                        }
                        resetGesture()
                    }
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
            MotionEvent.ACTION_CANCEL -> cancelGesture()
        }
        return true
    }
    private fun eraseSamples(event: MotionEvent, i: Int) {
        val operation = erasing ?: return
        for (h in 0..event.historySize) {
            val x = model.viewport.worldX(if (h < event.historySize) event.getHistoricalX(i, h) else event.getX(i))
            val y = model.viewport.worldY(if (h < event.historySize) event.getHistoricalY(i, h) else event.getY(i))
            if (!x.isFinite() || !y.isFinite()) continue
            if (model.hasSelection && model.hitsSelection(x, y, eraseRadius)) {
                model.edits.endErase(operation)
                erasing = null
                model.deleteSelection()
                performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                erasingSelectionDeleted = true
                lastX = x; lastY = y
                cursor = lastX to lastY
                postInvalidateOnAnimation()
                return
            }
            model.erase(operation, lastX, lastY, x, y, eraseRadius, contactTargets)
            lastX = x; lastY = y
        }
        cursor = lastX to lastY
        postInvalidateOnAnimation()
    }
    private fun selectionSamples(event: MotionEvent, i: Int) {
        for (h in 0..event.historySize) {
            val x = model.viewport.worldX(if (h < event.historySize) event.getHistoricalX(i, h) else event.getX(i))
            val y = model.viewport.worldY(if (h < event.historySize) event.getHistoricalY(i, h) else event.getY(i))
            if (!x.isFinite() || !y.isFinite()) continue
            if (imageResizing) model.resizableImage?.let { image ->
                val dx = x - selectionStart.x; val dy = y - selectionStart.y
                model.previewImageResize(1f + (dx * image.width + dy * image.height) / (image.width * image.width + image.height * image.height))
            }
            else if (selectionMoving) model.previewSelectionMove(x - selectionStart.x, y - selectionStart.y)
            else lasso?.let { points ->
                if (lassoMode == LassoMode.RECTANGLE) {
                    points.clear()
                    points.addAll(rectangleLasso(selectionStart, WorldPoint(x, y)))
                    return@let
                }
                val previous = points.last()
                if (hypot(x - previous.x, y - previous.y) * scale >= 1f) points.add(WorldPoint(x, y))
                if (points.size > 4096) {
                    val reduced = points.filterIndexed { index, _ -> index % 2 == 0 || index == points.lastIndex }
                    points.clear(); points.addAll(reduced)
                }
            }
        }
        postInvalidateOnAnimation()
    }
    fun cancelGesture(dismissMenu: Boolean = true) {
        cancelLongPress()
        spaceExitTouches?.forEach { it.event.recycle() }
        spaceExitTouches?.clear()
        spaceExitTouches = null
        if (dismissMenu) dismissCanvasMenu()
        if (spaceInsertionY != null) {
            spaceInsertionY = null; spaceDragStart = null; fingerDevice = null
            model.cancelSpaceInsertion()
        } else model.cancelPendingSpaceInsertion()
        finishFingerGesture(canceled = true)
        val erase = erasing
        if (selectionMoving || lasso != null) model.cancelSelectionMove()
        resetGesture()
        liveInk.cancelActiveStroke()?.let { model.edits.cancelStroke(it) }
        erase?.let { model.edits.endErase(it, canceled = true) }
    }
    private fun resetGesture() {
        removeCallbacks(holdLineTimer)
        holdLine = null; linePreview = null
        pointerId = null; activeDevice = null; erasing = null; erasingSelectionDeleted = false; cursor = null
        contactTargets = null
        model.penButton.endContact()
        model.buttonChanged()
        lasso = null; selectionMoving = false; imageResizing = false; imagePinching = false
        invalidate()
    }
    /** No synchronous render-thread flush during drawing. Only completed inputs survive recreation. */
    fun settleForPause(dismissMenu: Boolean = true) {
        model.prefetchIdle.contact(false)
        stylusNear = false
        finishFingerGesture()
        cancelGesture(dismissMenu)
        liveInk.settle(
            onRecovered = { operation, stroke -> model.resolveCompletedStroke(operation, stroke) },
            onCanceled = { model.edits.cancelStroke(it) },
        )
        model.viewportChanged()
    }
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        drawMarkFlashes(canvas)
        linePreview?.let { stroke ->
            canvas.save()
            canvas.concat(strokeToView)
            renderer.draw(canvas, stroke, strokeToView)
            canvas.restore()
            holdLine?.let { line ->
                val label = String.format(java.util.Locale.ROOT, "%.1f°", line.angle)
                val padding = 8f * resources.displayMetrics.density
                val textWidth = anglePaint.measureText(label)
                val boxWidth = textWidth + padding * 2
                val boxHeight = anglePaint.fontSpacing + padding * 2
                val left = (model.viewport.screenX(line.end.x) + padding * 2).coerceIn(0f, (width - boxWidth).coerceAtLeast(0f))
                val top = (model.viewport.screenY(line.end.y) - boxHeight - padding * 2).coerceIn(0f, (height - boxHeight).coerceAtLeast(0f))
                canvas.drawRoundRect(left, top, left + boxWidth, top + boxHeight, padding, padding, angleBackground)
                canvas.drawText(label, left + padding, top + padding - anglePaint.fontMetrics.top, anglePaint)
            }
        }
        spaceInsertionY?.let {
            val bottom = spaceHandleY()
            val centerX = width / 2f
            canvas.drawLine(0f, bottom, width.toFloat(), bottom, spaceBarPaint)
            canvas.drawCircle(centerX, bottom, spaceHandleRadius, spaceHandleFill)
            // Division sign with an upward chevron above the bar and a downward one below it.
            val unit = spaceHandleRadius / 12f
            spaceHandlePath.rewind()
            spaceHandlePath.moveTo(centerX - 3 * unit, bottom - 5 * unit)
            spaceHandlePath.lineTo(centerX, bottom - 8 * unit)
            spaceHandlePath.lineTo(centerX + 3 * unit, bottom - 5 * unit)
            spaceHandlePath.moveTo(centerX - 5 * unit, bottom)
            spaceHandlePath.lineTo(centerX + 5 * unit, bottom)
            spaceHandlePath.moveTo(centerX - 3 * unit, bottom + 5 * unit)
            spaceHandlePath.lineTo(centerX, bottom + 8 * unit)
            spaceHandlePath.lineTo(centerX + 3 * unit, bottom + 5 * unit)
            canvas.drawPath(spaceHandlePath, spaceHandleIcon)
        }
        model.selectionBounds?.takeUnless { model.insertingSpace }?.let { b ->
            val dx = model.selectionOffset.x; val dy = model.selectionOffset.y
            val left = model.viewport.screenX(b.left + dx) - 4f
            val top = model.viewport.screenY(b.top + dy) - 4f
            val right = model.viewport.screenX(b.left + (b.right - b.left) * model.selectionScale + dx) + 4f
            val bottom = model.viewport.screenY(b.top + (b.bottom - b.top) * model.selectionScale + dy) + 4f
            canvas.drawRect(left, top, right, bottom, selectionFill)
            canvas.drawRect(left, top, right, bottom, selectionPaint)
            resizeHandle()?.let { handle ->
                canvas.drawCircle(handle.x, handle.y, resizeHandleRadius, spaceHandleFill)
                val r = resizeHandleRadius * 0.45f
                canvas.drawLine(handle.x - r, handle.y - r, handle.x + r, handle.y + r, spaceHandleIcon)
                canvas.drawLine(handle.x - r, handle.y - r, handle.x - r, handle.y, spaceHandleIcon)
                canvas.drawLine(handle.x - r, handle.y - r, handle.x, handle.y - r, spaceHandleIcon)
                canvas.drawLine(handle.x + r, handle.y + r, handle.x + r, handle.y, spaceHandleIcon)
                canvas.drawLine(handle.x + r, handle.y + r, handle.x, handle.y + r, spaceHandleIcon)
            }
        }
        lasso?.takeIf { it.isNotEmpty() }?.let { points ->
            val path = Path()
            path.moveTo(model.viewport.screenX(points.first().x), model.viewport.screenY(points.first().y))
            points.drop(1).forEach { path.lineTo(model.viewport.screenX(it.x), model.viewport.screenY(it.y)) }
            path.close(); canvas.drawPath(path, selectionPaint)
        }
        cursor?.let { (x, y) ->
            // Indicate eraser size; sweep tests additionally cover travel between samples.
            val r = eraseRadius * scale
            val sx = model.viewport.screenX(x); val sy = model.viewport.screenY(y)
            canvas.drawCircle(sx, sy, r, cursorPaint)
        }
        drawScrollIndicators(canvas)
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    override fun computeVerticalScrollRange() = (maxOf(model.contentBottom + 200f, model.viewport.bottom) * scale).toInt().coerceAtLeast(height)
    override fun computeVerticalScrollExtent() = height
    override fun computeVerticalScrollOffset() = (model.viewport.position.top * scale).toInt()
    override fun computeHorizontalScrollRange() = (Viewport.WIDTH * scale).toInt().coerceAtLeast(width)
    override fun computeHorizontalScrollExtent() = width
    override fun computeHorizontalScrollOffset() = (model.viewport.position.left * scale).toInt()

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        if ((0 until event.pointerCount).any { event.getToolType(it) == MotionEvent.TOOL_TYPE_STYLUS || event.getToolType(it) == MotionEvent.TOOL_TYPE_ERASER }) {
            stylusNear = event.actionMasked != MotionEvent.ACTION_HOVER_EXIT
            if (stylusNear) finishFingerGesture(canceled = true)
        }
        return super.dispatchHoverEvent(event)
    }
    private fun fingerEvent(event: MotionEvent) {
        if (stylusNear || model.penButton.held) { finishFingerGesture(canceled = true); return }
        if (spaceInsertionY != null) {
            cancelLongPress()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.getToolType(event.actionIndex) == MotionEvent.TOOL_TYPE_FINGER &&
                        hitsSpaceHandle(event.x, event.y)) {
                        fingerDevice = event.deviceId
                        spaceDragStart = event.y
                        spaceDragOffset = model.selectionOffset.y
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancelGesture()
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val start = spaceDragStart
                    if (start != null && fingerDevice == event.deviceId) {
                        model.previewSelectionMove(0f, (spaceDragOffset + (event.y - start) / scale).coerceAtLeast(0f))
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            if (event.flags and MotionEvent.FLAG_CANCELED != 0) cancelGesture()
                            else {
                                spaceDragStart = null; fingerDevice = null
                            }
                        }
                    }
                }
            }
            invalidate()
            return
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (canvasMenuVisible) { dismissCanvasMenu(); return }
            if (model.ui.value.busy || event.getToolType(event.actionIndex) != MotionEvent.TOOL_TYPE_FINGER) return
            val x = model.viewport.worldX(event.x); val y = model.viewport.worldY(event.y)
            imageResizing = resizeHandle()?.let { hypot(event.x - it.x, event.y - it.y) <= resizeHandleRadius * 2 } == true
            val moveSelection = imageResizing || model.beginCanvasContact(x, y)
            if (!moveSelection && model.penButton.lassoHeld) return
            fingerDevice = event.deviceId; fingerStart = model.viewport.position
            if (moveSelection) {
                fingerSelectionId = event.getPointerId(event.actionIndex)
                selectionMoving = true; selectionStart = WorldPoint(x, y)
                model.beginSelectionGesture()
            }
            longPressPoint = WorldPoint(event.x, event.y)
            longPressWorldY = y
            longPressPointerId = event.getPointerId(event.actionIndex)
            if (!moveSelection && !initialInkPreparing) postDelayed(fingerLongPress, ViewConfiguration.getLongPressTimeout().toLong())
        }
        if (fingerDevice != event.deviceId) return
        if (event.pointerCount != 1 || event.actionMasked == MotionEvent.ACTION_CANCEL ||
            event.actionMasked == MotionEvent.ACTION_UP) cancelLongPress()
        longPressPoint?.let { start ->
            if ((0..event.historySize).any { h ->
                val x = if (h < event.historySize) event.getHistoricalX(0, h) else event.x
                val y = if (h < event.historySize) event.getHistoricalY(0, h) else event.y
                hypot(x - start.x, y - start.y) > touchSlop
            }) cancelLongPress()
        }
        if (fingerSelectionId != null && event.actionMasked == MotionEvent.ACTION_POINTER_DOWN &&
            event.getToolType(event.actionIndex) == MotionEvent.TOOL_TYPE_FINGER) {
            val i = event.actionIndex
            if (!model.beginCanvasContact(model.viewport.worldX(event.getX(i)), model.viewport.worldY(event.getY(i)))) {
                // A second finger outside the moving selection begins the normal pan/pinch gesture.
                finishFingerGesture(canceled = true)
                fingerDevice = event.deviceId; fingerStart = model.viewport.position
            } else if (model.preferences.value.value.pinchResizeMedia && model.resizableImage != null && event.pointerCount == 2) {
                imagePinching = true
                imageResizing = false
                imagePinchSpan = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                imagePinchScale = model.selectionScale
                val image = checkNotNull(model.resizableImage)
                imagePinchCenter = WorldPoint(image.left + image.width * imagePinchScale / 2f + model.selectionOffset.x,
                    image.top + image.height * imagePinchScale / 2f + model.selectionOffset.y)
            }
        }
        fingerSelectionId?.let { id ->
            val i = event.findPointerIndex(id)
            val canceled = event.actionMasked == MotionEvent.ACTION_CANCEL ||
                (Build.VERSION.SDK_INT >= 33 &&
                    (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_POINTER_UP) &&
                    event.flags and MotionEvent.FLAG_CANCELED != 0)
            if (canceled || i < 0) finishFingerGesture(canceled = true)
            else if (imagePinching) {
                if (event.pointerCount >= 2 && imagePinchSpan > 0f) {
                    val span = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                    model.previewImagePinch(imagePinchScale * span / imagePinchSpan, imagePinchCenter)
                }
                if (event.actionMasked == MotionEvent.ACTION_POINTER_UP || event.actionMasked == MotionEvent.ACTION_UP) finishFingerGesture()
            }
            else when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> selectionSamples(event, i)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == id) {
                    selectionSamples(event, i)
                    finishFingerGesture()
                    if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                }
            }
            return
        }
        if (model.ui.value.busy || model.penButton.lassoHeld) { finishFingerGesture(canceled = true); return }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            finishFingerGesture(canceled = event.actionMasked == MotionEvent.ACTION_CANCEL)
            return
        }
        val points = (0 until event.pointerCount).filter {
            event.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER &&
                !(event.actionMasked == MotionEvent.ACTION_POINTER_UP && it == event.actionIndex)
        }.sortedBy { event.getPointerId(it) }.take(2)
        if (points.isEmpty()) return
        val x = points.sumOf { event.getX(it).toDouble() }.toFloat() / points.size
        val y = points.sumOf { event.getY(it).toDouble() }.toFloat() / points.size
        val span = if (points.size == 2) hypot(event.getX(points[0]) - event.getX(points[1]), event.getY(points[0]) - event.getY(points[1])) else 0f
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val factor = if (span > 0 && fingerSpan > 0) span / fingerSpan else 1f
            model.transformViewport(fingerFocusX, fingerFocusY, x, y, factor)
            updateTransforms(); completed.invalidate()
        }
        fingerFocusX = x; fingerFocusY = y; fingerSpan = span
    }
    private fun finishFingerGesture(canceled: Boolean = false) {
        cancelLongPress()
        val initial = fingerStart ?: return
        fingerDevice = null; fingerStart = null
        if (fingerSelectionId != null) {
            fingerSelectionId = null; selectionMoving = false; imageResizing = false; imagePinching = false
            if (canceled) model.cancelSelectionMove() else model.commitSelectionMove()
            completed.invalidate(); invalidate()
            return
        }
        if (canceled) model.viewport.restore(initial)
        updateTransforms(); completed.invalidate()
        if (!canceled && initial != model.viewport.position) model.viewportChanged()
    }
}
