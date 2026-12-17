package jp.handwriting.note.editor

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.ceil

private val MARKS_PREVIEW_BOTTOM_PADDING = 152.dp

internal class PreviewDocument(val bottom: Float, val rows: List<StarPreviewRows.Row>,
    val underlineRows: List<StarPreviewRows.Row> = emptyList(),
    val starsLoading: Boolean = false, val render: suspend (RectF) -> Bitmap)

internal object UnderlinePreviewRows {
    fun group(lines: List<StrokeIndex.Bounds>): List<StarPreviewRows.Row> =
        StarPreviewRows.group(lines).map { row ->
            StarPreviewRows.Row((row.top - 126f).coerceAtLeast(0f), row.bottom)
        }
}

@Composable
internal fun NotePreview(model: EditorViewModel, modifier: Modifier = Modifier, onRight: Boolean = false,
    renderContent: Boolean = true) {
    val ui by model.ui.collectAsStateWithLifecycle()
    val workspace by model.workspace.collectAsStateWithLifecycle()
    val visibleRegion by model.visibleRegion.collectAsStateWithLifecycle()
    val note = workspace.current ?: return
    val openingRevision = model.openingPreviewRevision
    var document by remember(note.id, openingRevision) { mutableStateOf<PreviewDocument?>(null) }
    var cachedStars by remember(note.id, openingRevision) { mutableStateOf<List<PreviewStarMark>>(emptyList()) }
    var starIndexLoading by remember(note.id, openingRevision) { mutableStateOf(false) }
    LaunchedEffect(note.id, openingRevision, renderContent) {
        if (!renderContent) {
            cachedStars = emptyList()
            starIndexLoading = false
        } else {
            starIndexLoading = true
            try { cachedStars = model.previewStarIndex(note.id).orEmpty() }
            finally { starIndexLoading = false }
        }
    }
    LaunchedEffect(note.id, openingRevision, note.paper, renderContent) {
        if (!renderContent) return@LaunchedEffect
        // Hydration publishes frequently. Finish each snapshot instead of restarting a debounce
        // (and the first preview) until the entire note has arrived.
        // Finishing a viewport read alone does not change the preview document.
        val changes = snapshotFlow { Triple(ui.contentRevision to ui.busy, cachedStars, starIndexLoading) }
            .filter { !it.first.second }.map { Triple(it.first.first, it.second, it.third) }
            .distinctUntilChanged().conflate()
        val starCache = mutableMapOf<String, StrokeIndex.Bounds?>()
        var raster: Pair<Long, suspend (RectF) -> Bitmap>? = null
        changes.collect {
            if (model.workspace.value.current?.id != note.id) return@collect
            val entries = model.edits.snapshot()
            val strokes = entries.map { it.value }
            val bottom = maxOf(Viewport.WIDTH, model.contentBottom + 24f)
            val revision = model.edits.revision
            val render = raster?.takeIf { it.first == revision }?.second
                ?: model.previewRasterSnapshotOrNull(note.id)?.also { raster = revision to it }
                ?: return@collect
            val loadedIds = model.previewStarLoadedIds()
            val indexedStars = it.second.filter { mark -> mark.kind == PreviewMarkKind.STAR }.associateBy { mark -> mark.storageId }
            val indexedUnderlines = it.second.filter { mark -> mark.kind == PreviewMarkKind.UNDERLINE }.associateBy { mark -> mark.storageId }
            fun snapshot(): PreviewDocument {
                val stars = indexedStars.values.filter { mark -> mark.id !in loadedIds }.map { mark -> mark.bounds } +
                    strokes.mapNotNull { stroke -> indexedStars[stroke.storageId]?.bounds ?: starCache[stroke.storageId] }
                val underlines = indexedUnderlines.values.filter { mark -> mark.id !in loadedIds }.map { mark -> mark.bounds } +
                    strokes.filter { it.underlineMark }.mapNotNull { stroke ->
                        stroke.bounds?.let { StrokeIndex.Bounds(it.xMin, it.yMin, it.xMax, it.yMax) }
                    }
                return PreviewDocument(bottom, StarPreviewRows.group(stars), UnderlinePreviewRows.group(underlines), it.third, render)
            }
            // Ink is usable before recognition and before the unread regions finish loading.
            document = snapshot()
            val foundStars = withContext(Dispatchers.Default) {
                starCache.keys.retainAll(entries.map { it.value.storageId }.toSet())
                var found = false
                entries.forEach { entry ->
                    currentCoroutineContext().ensureActive()
                    val stroke = entry.value
                    if (stroke.storageId !in indexedStars && !starCache.containsKey(stroke.storageId)) {
                        val ink = stroke.inkOrNull
                        val bounds = stroke.bounds
                        starCache[stroke.storageId] = if (ink != null && bounds != null &&
                            SingleStrokeStar.matches(ink.inputs)) StrokeIndex.Bounds(bounds.xMin, bounds.yMin, bounds.xMax, bounds.yMax) else null
                        if (starCache[stroke.storageId] != null) found = true
                    }
                }
                found
            }
            if (foundStars) document = snapshot()
            delay(300)
        }
    }
    key(note.id) {
        Box(modifier) {
            NotePreview(document, visibleRegion, ui.busy || workspace.working, Modifier.fillMaxSize(), onRight, renderContent,
                onMove = model::moveViewportFromPreview, onMoveEnd = model::viewportChanged)
        }
    }
}

/** Shared by the live editor and the immutable merge review. Navigation belongs to the caller. */
@Composable
internal fun NotePreview(document: PreviewDocument?, visibleRegion: StrokeIndex.Bounds, busy: Boolean,
    modifier: Modifier = Modifier, onRight: Boolean = false, renderContent: Boolean = true,
    onMove: (Float, Float) -> Unit, onMoveEnd: () -> Unit = {}) {
    var filter by remember { mutableStateOf<PreviewMarkKind?>(null) }
    val state = rememberLazyListState()
    val starState = rememberLazyListState()
    val underlineState = rememberLazyListState()
    Box(modifier) {
        if (renderContent) {
            val contentModifier = Modifier.fillMaxSize()
            when (val kind = filter) {
                null -> WholeNotePreview(document, visibleRegion, busy, state, contentModifier, onMove, onMoveEnd)
                else -> MarkedRowsPreview(document, kind, visibleRegion, busy,
                    if (kind == PreviewMarkKind.STAR) starState else underlineState, contentModifier, onMove, onMoveEnd)
            }
        }
        Column(Modifier.align(if (onRight) AbsoluteAlignment.BottomRight else AbsoluteAlignment.BottomLeft).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PreviewUnderlineButton(filter == PreviewMarkKind.UNDERLINE, {
                filter = if (filter == PreviewMarkKind.UNDERLINE) null else PreviewMarkKind.UNDERLINE
            }, Modifier)
            PreviewStarButton(filter == PreviewMarkKind.STAR, {
                filter = if (filter == PreviewMarkKind.STAR) null else PreviewMarkKind.STAR
            }, Modifier)
        }
    }
}

@Composable
private fun PreviewUnderlineButton(checked: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val tint = if (checked) colors.onPrimary else colors.onPrimaryContainer
    FloatingActionButton(onClick = onClick, containerColor = if (checked) colors.primary else colors.primaryContainer,
        modifier = modifier.semantics {
        contentDescription = AppMessages.text(R.string.preview_underline_filter)
        role = Role.Switch
        toggleableState = ToggleableState(checked)
    }) {
        Canvas(Modifier.size(24.dp)) {
            val glyph = Path().apply {
                moveTo(size.width * 0.24f, size.height * 0.14f)
                lineTo(size.width * 0.24f, size.height * 0.44f)
                quadraticTo(size.width * 0.24f, size.height * 0.67f, center.x, size.height * 0.67f)
                quadraticTo(size.width * 0.76f, size.height * 0.67f, size.width * 0.76f, size.height * 0.44f)
                lineTo(size.width * 0.76f, size.height * 0.14f)
            }
            drawPath(glyph, tint, style = Stroke(2.dp.toPx()))
            drawLine(tint, Offset(size.width * 0.15f, size.height * 0.86f),
                Offset(size.width * 0.85f, size.height * 0.86f), 2.dp.toPx())
        }
    }
}

@Composable
private fun PreviewStarButton(checked: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val progress by animateFloatAsState(if (checked) 1f else 0f, tween(240), label = "previewStarFill")
    val tint = MaterialTheme.colorScheme.onPrimaryContainer
    FloatingActionButton(onClick = onClick, modifier = modifier.semantics {
        contentDescription = AppMessages.text(R.string.preview_star_filter)
        role = Role.Switch
        toggleableState = ToggleableState(checked)
    }) {
        Canvas(Modifier.size(24.dp)) {
            val radius = size.minDimension * (0.46f + 0.04f * kotlin.math.sin(progress * kotlin.math.PI).toFloat())
            val star = Path().apply {
                repeat(10) { index ->
                    val angle = -kotlin.math.PI / 2 + index * kotlin.math.PI / 5
                    val r = radius * if (index % 2 == 0) 1f else 0.45f
                    val x = center.x + r * kotlin.math.cos(angle).toFloat()
                    val y = center.y + r * kotlin.math.sin(angle).toFloat()
                    if (index == 0) moveTo(x, y) else lineTo(x, y)
                }
                close()
            }
            drawPath(star, tint, alpha = progress)
            drawPath(star, tint, style = Stroke(1.7.dp.toPx(), join = StrokeJoin.Round))
        }
    }
}

@Composable
private fun MarkedRowsPreview(document: PreviewDocument?, kind: PreviewMarkKind, visibleRegion: StrokeIndex.Bounds,
    busy: Boolean, state: LazyListState, modifier: Modifier, onMove: (Float, Float) -> Unit, onMoveEnd: () -> Unit) {
    val stars = kind == PreviewMarkKind.STAR
    val rows = if (stars) document?.rows.orEmpty() else document?.underlineRows.orEmpty()
    if (document == null || (rows.isEmpty() && document.starsLoading)) {
        Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
    } else if (rows.isEmpty()) {
        Box(modifier.padding(12.dp), contentAlignment = Alignment.Center) {
            Text(AppMessages.text(if (stars) R.string.preview_no_stars else R.string.preview_no_underlines),
                style = MaterialTheme.typography.bodySmall)
        }
    } else LazyColumn(modifier.semantics {
        contentDescription = AppMessages.text(if (stars) R.string.preview_star_rows else R.string.preview_underline_rows)
    },
        state = state, contentPadding = PaddingValues(top = 8.dp, bottom = MARKS_PREVIEW_BOTTOM_PADDING), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(rows.size) { index ->
            val row = rows[index]
            Box(Modifier.fillMaxWidth().semantics {
                contentDescription = AppMessages.text(if (stars) R.string.preview_star_row else R.string.preview_underline_row, index + 1)
            }.clickable(enabled = !busy) {
                val height = visibleRegion.bottom - visibleRegion.top
                onMove(visibleRegion.left, ((row.top + row.bottom - height) / 2f).coerceAtLeast(0f))
                onMoveEnd()
            }) {
                PreviewBand(document, row.top, row.bottom, visibleRegion, showViewport = false)
            }
        }
    }
}

@Composable
private fun WholeNotePreview(document: PreviewDocument?, visibleRegion: StrokeIndex.Bounds,
    busy: Boolean, state: LazyListState, modifier: Modifier, onMove: (Float, Float) -> Unit, onMoveEnd: () -> Unit) {
    var dragging by remember { mutableStateOf(false) }
    val currentRegion by rememberUpdatedState(visibleRegion)
    val currentBusy by rememberUpdatedState(busy)
    val currentMove by rememberUpdatedState(onMove)
    val currentMoveEnd by rememberUpdatedState(onMoveEnd)
    val documentBottom by rememberUpdatedState(document?.bottom ?: 1000f)
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val scale = with(density) { maxWidth.toPx() } / Viewport.WIDTH
        val paneHeight = with(density) { maxHeight.toPx() }
        val margin = with(density) { 16.dp.toPx() }.coerceAtMost(paneHeight / 10f)
        LaunchedEffect(visibleRegion, scale, paneHeight, document != null, dragging) {
            if (dragging || document == null || scale <= 0f) return@LaunchedEffect
            val scroll = state.firstVisibleItemIndex * Viewport.WIDTH * scale + state.firstVisibleItemScrollOffset
            val top = visibleRegion.top * scale
            val bottom = visibleRegion.bottom * scale
            val target = when {
                bottom - top >= paneHeight - 2f * margin -> top - margin
                top < scroll + margin -> top - margin
                bottom > scroll + paneHeight - margin -> bottom - paneHeight + margin
                else -> return@LaunchedEffect
            }.coerceAtLeast(0f)
            val bandPixels = Viewport.WIDTH * scale
            state.scrollToItem((target / bandPixels).toInt(), (target % bandPixels).toInt())
        }
        LazyColumn(Modifier.fillMaxSize().semantics { contentDescription = AppMessages.text(R.string.note_preview) }
            .pointerInput(scale) {
                detectTapGestures(onDoubleTap = { position ->
                    if (currentBusy || scale <= 0f) return@detectTapGestures
                    val band = state.layoutInfo.visibleItemsInfo.firstOrNull {
                        position.y >= it.offset && position.y < it.offset + it.size
                    } ?: return@detectTapGestures
                    val targetX = position.x / scale
                    val targetY = band.index * Viewport.WIDTH + (position.y - band.offset) / scale
                    val width = currentRegion.right - currentRegion.left
                    val height = currentRegion.bottom - currentRegion.top
                    currentMove((targetX - width / 2f).coerceAtLeast(0f),
                        (targetY - height / 2f).coerceAtLeast(0f))
                    currentMoveEnd()
                })
            }
            .pointerInput(scale) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val scroll = state.firstVisibleItemIndex * Viewport.WIDTH * scale + state.firstVisibleItemScrollOffset
                    val region = currentRegion
                    val x = down.position.x / scale
                    val y = (down.position.y + scroll) / scale
                    val tolerance = 8.dp.toPx() / scale
                    if (!currentBusy && x in (region.left - tolerance)..(region.right + tolerance) &&
                        y in (region.top - tolerance)..(region.bottom + tolerance)) {
                        down.consume()
                        dragging = true
                        val maximumTop = (maxOf(documentBottom, region.bottom) - (region.bottom - region.top)).coerceAtLeast(0f)
                        try {
                            while (true) {
                                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                                change.consume()
                                if (!change.pressed) break
                                val delta = (change.position - down.position) / scale
                                currentMove(region.left + delta.x, (region.top + delta.y).coerceIn(0f, maximumTop))
                            }
                        } finally {
                            dragging = false
                            currentMoveEnd()
                        }
                    }
                }
            },
            state = state, contentPadding = PaddingValues(bottom = MARKS_PREVIEW_BOTTOM_PADDING),
            horizontalAlignment = Alignment.CenterHorizontally) {
            document?.let { snapshot ->
                // Only visible bands allocate bitmaps, even for very long documents.
                val previewBottom = maxOf(snapshot.bottom, visibleRegion.bottom)
                items(count = ceil(previewBottom / Viewport.WIDTH).toInt(), key = { it }) { band ->
                    val top = band * Viewport.WIDTH
                    val bottom = minOf(top + Viewport.WIDTH, previewBottom)
                    PreviewBand(snapshot, top, bottom, visibleRegion)
                }
            }
        }
    }
}

@Composable
private fun PreviewBand(document: PreviewDocument, top: Float, bottom: Float, visibleRegion: StrokeIndex.Bounds,
    showViewport: Boolean = true) {
    val frameColor = MaterialTheme.colorScheme.primary
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val render by rememberUpdatedState(document.render)
    LaunchedEffect(top, bottom, retry) {
        snapshotFlow { render }.conflate().collect { drawBand ->
            failed = false
            try {
                bitmap = withContext(Dispatchers.Default) {
                    drawBand(RectF(0f, top, Viewport.WIDTH, bottom))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
    }
    Surface(Modifier.fillMaxWidth().aspectRatio(Viewport.WIDTH / (bottom - top))) {
        Box(Modifier.drawWithContent {
            drawContent()
            val scale = size.width / Viewport.WIDTH
            if (showViewport && visibleRegion.bottom > top && visibleRegion.top < bottom) {
                val inset = 1.5.dp.toPx()
                val origin = Offset(visibleRegion.left * scale + inset, (visibleRegion.top - top) * scale + inset)
                val area = Size(((visibleRegion.right - visibleRegion.left) * scale - 2f * inset).coerceAtLeast(0f),
                    ((visibleRegion.bottom - visibleRegion.top) * scale - 2f * inset).coerceAtLeast(0f))
                clipRect {
                    drawRect(frameColor.copy(alpha = 0.08f), origin, area)
                    drawRect(Color.White, origin, area, style = Stroke(3.dp.toPx()))
                    drawRect(frameColor, origin, area, style = Stroke(1.5.dp.toPx()))
                }
            }
        }, contentAlignment = Alignment.Center) {
            bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
            if (failed) TextButton(onClick = { retry++ }) { Text(AppMessages.text(R.string.preview_retry)) }
            else if (bitmap == null) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        }
    }
}
