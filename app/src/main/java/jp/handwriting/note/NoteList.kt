package jp.handwriting.note

import jp.handwriting.note.AppMessages
import jp.handwriting.note.R

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.handwriting.note.editor.*
import jp.handwriting.note.storage.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val noteDate = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

internal const val LIST_TWO_PANE_MIN_WIDTH_DP = 700f

internal fun shouldUseTwoPaneList(
    isGrid: Boolean,
    availableWidthDp: Float,
    hasFolders: Boolean,
): Boolean = !isGrid && hasFolders && availableWidthDp >= LIST_TWO_PANE_MIN_WIDTH_DP

internal fun calculateFolderPaneWidthDp(availableWidthDp: Float): Float =
    (availableWidthDp * 0.32f).coerceIn(220f, 320f)

internal enum class FolderDragAction { NONE, MOVE_INTO, REORDER }

internal fun resolveFolderDragAction(
    point: Offset,
    targetBounds: Rect,
    grid: Boolean,
    fromIndex: Int,
    toIndex: Int,
): FolderDragAction {
    if (!targetBounds.contains(point) || fromIndex < 0 || toIndex < 0 || fromIndex == toIndex) {
        return FolderDragAction.NONE
    }
    val movingForward = fromIndex < toIndex
    return if (grid) {
        val marginX = targetBounds.width * 0.22f
        val marginY = targetBounds.height * 0.22f
        val inReorderEdge = if (movingForward) {
            point.x >= targetBounds.right - marginX || point.y >= targetBounds.bottom - marginY
        } else {
            point.x <= targetBounds.left + marginX || point.y <= targetBounds.top + marginY
        }
        val inApproachEdge = if (movingForward) {
            point.x <= targetBounds.left + marginX || point.y <= targetBounds.top + marginY
        } else {
            point.x >= targetBounds.right - marginX || point.y >= targetBounds.bottom - marginY
        }
        when {
            inReorderEdge -> FolderDragAction.REORDER
            !inApproachEdge -> FolderDragAction.MOVE_INTO
            else -> FolderDragAction.NONE
        }
    } else {
        val marginY = targetBounds.height * 0.25f
        val inReorderEdge = if (movingForward) {
            point.y >= targetBounds.bottom - marginY
        } else {
            point.y <= targetBounds.top + marginY
        }
        val inApproachEdge = if (movingForward) {
            point.y <= targetBounds.top + marginY
        } else {
            point.y >= targetBounds.bottom - marginY
        }
        when {
            inReorderEdge -> FolderDragAction.REORDER
            !inApproachEdge -> FolderDragAction.MOVE_INTO
            else -> FolderDragAction.NONE
        }
    }
}

internal fun calculateGridColumnCount(
    availableSizePx: Int,
    spacingPx: Int,
    maxColumns: Int,
    minCellWidthPx: Int,
): Int {
    val safeMax = maxColumns.coerceAtLeast(1)
    val safeMinWidth = minCellWidthPx.coerceAtLeast(1)
    val safeSpacing = spacingPx.coerceAtLeast(0)
    val fit = ((availableSizePx + safeSpacing) / (safeMinWidth + safeSpacing)).coerceAtLeast(1)
    return minOf(safeMax, fit)
}

private class MaxColumnsGridCells(
    private val maxColumns: Int,
    private val minCellWidth: Dp = 96.dp,
) : GridCells {
    override fun Density.calculateCrossAxisCellSizes(availableSize: Int, spacing: Int): List<Int> {
        val count = calculateGridColumnCount(availableSize, spacing, maxColumns, minCellWidth.roundToPx())
        val gridSizeWithoutSpacing = (availableSize - spacing * (count - 1)).coerceAtLeast(0)
        val slotSize = gridSizeWithoutSpacing / count
        val remainder = gridSizeWithoutSpacing % count
        return List(count) { index -> slotSize + if (index < remainder) 1 else 0 }
    }

    override fun equals(other: Any?): Boolean =
        other is MaxColumnsGridCells && maxColumns == other.maxColumns && minCellWidth == other.minCellWidth

    override fun hashCode(): Int = 31 * maxColumns + minCellWidth.hashCode()
}

@Stable
private class NoteDrag {
    var note by mutableStateOf<NoteSummary?>(null)
    var folder by mutableStateOf<NoteFolder?>(null)
    var position by mutableStateOf(Offset.Zero)
    var grab by mutableStateOf(Offset.Zero)
    var width by mutableFloatStateOf(0f)
    var order by mutableStateOf<List<String>?>(null)
    var folderOrder by mutableStateOf<List<String>?>(null)
    var destination by mutableStateOf<String?>(null)
    var breadcrumbDestination by mutableStateOf<String?>(null)
    var parentDrop by mutableStateOf(false)
    var originFolder: String? = null
    var initialOrder = emptyList<String>()
    var initialFolderOrder = emptyList<String>()
    var movement = Offset.Zero
    var moved by mutableStateOf(false)
    val active get() = note != null || folder != null
    fun clear() {
        note = null; folder = null; order = null; folderOrder = null
        destination = null; breadcrumbDestination = null; parentDrop = false
        originFolder = null; movement = Offset.Zero; moved = false
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NoteList(notes: List<NoteSummary>, working: Boolean, model: EditorViewModel, folder: String?, onFolder: (String?) -> Unit, onSettings: () -> Unit) {
    val library by model.library.collectAsStateWithLifecycle()
    val workspace by model.workspace.collectAsStateWithLifecycle()
    val data = library.value
    var create by remember { mutableStateOf<String?>(null) }
    var rename by remember { mutableStateOf<NoteSummary?>(null) }
    var renameFolder by remember { mutableStateOf<NoteFolder?>(null) }
    var colorFolder by remember { mutableStateOf<NoteFolder?>(null) }
    var delete by remember { mutableStateOf<NoteSummary?>(null) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    var folderSortMenu by remember { mutableStateOf(false) }
    var noteSortMenu by remember { mutableStateOf(false) }
    var viewMenu by remember { mutableStateOf(false) }
    var actionNote by remember(folder) { mutableStateOf<String?>(null) }
    var actionFolder by remember(folder) { mutableStateOf<String?>(null) }
    val current = data.folders.firstOrNull { it.id == folder }
    LaunchedEffect(data.folders, working, folder) { if (!working && folder != null && current == null) onFolder(null) }
    BackHandler(folder != null) { onFolder(current?.parent) }
    BackHandler(actionNote != null || actionFolder != null) { actionNote = null; actionFolder = null }
    val savedFolders = remember(data.folders, data.folderSortFor(folder), folder) { data.foldersIn(folder) }
    val sorted = remember(data.locations, data.sortFor(folder), data.orders[folder.orEmpty()], notes, folder) {
        data.sorted(notes, folder)
    }
    val drag = remember { NoteDrag() }
    val dragFolderOrder = drag.folderOrder
    val folders = remember(dragFolderOrder, savedFolders) {
        dragFolderOrder?.let { order ->
            val ranks = order.withIndex().associate { it.value to it.index }
            savedFolders.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }
        } ?: savedFolders
    }
    val dragOrder = drag.order
    val visible = remember(dragOrder, sorted) {
        dragOrder?.let { order ->
            val ranks = order.withIndex().associate { it.value to it.index }
            sorted.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }
        } ?: sorted
    }
    val latestFolder by rememberUpdatedState(folder)
    val latestFolders by rememberUpdatedState(folders)
    val latestVisible by rememberUpdatedState(visible)
    val latestParent by rememberUpdatedState(current?.parent)
    val latestGrid by rememberUpdatedState(data.grid)
    val noteBounds = remember { mutableMapOf<String, Rect>() }
    val folderBounds = remember { mutableMapOf<String, Rect>() }
    val breadcrumbBounds = remember { mutableMapOf<String, Rect>() }
    var parentBounds by remember { mutableStateOf<Rect?>(null) }
    var rootPosition by remember { mutableStateOf(Offset.Zero) }
    var gridBounds by remember { mutableStateOf(Rect.Zero) }
    var folderPaneBounds by remember { mutableStateOf(Rect.Zero) }
    var notePaneBounds by remember { mutableStateOf(Rect.Zero) }
    val state = rememberLazyGridState()
    val folderListState = rememberLazyListState()
    val noteListState = rememberLazyListState()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scrollEdge = with(density) { 64.dp.toPx() }
    val touchSlop = androidx.compose.ui.platform.LocalViewConfiguration.current.touchSlop
    val latestWorking by rememberUpdatedState(working)
    var useTwoPaneListActive by remember { mutableStateOf(false) }
    LaunchedEffect(folder) {
        state.scrollToItem(0)
        folderListState.scrollToItem(0)
        noteListState.scrollToItem(0)
        if (drag.active) {
            drag.order = null
            drag.folderOrder = null
            drag.destination = null
            drag.breadcrumbDestination = null
            drag.parentDrop = false
        }
    }
    val hoverTarget: Pair<Boolean, String?>? = when {
        !drag.active || !drag.moved || working -> null
        drag.breadcrumbDestination != null -> true to drag.breadcrumbDestination!!.ifEmpty { null }
        drag.parentDrop && folder != null -> true to current?.parent
        drag.destination != null -> false to drag.destination
        else -> null
    }
    LaunchedEffect(hoverTarget) {
        val target = hoverTarget ?: return@LaunchedEffect
        val targetFolderId = target.second
        if (targetFolderId == folder || targetFolderId == drag.folder?.id) return@LaunchedEffect
        delay(700L)
        if (!drag.active || !drag.moved || latestWorking) return@LaunchedEffect
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        drag.destination = null
        drag.breadcrumbDestination = null
        drag.parentDrop = false
        onFolder(targetFolderId)
    }
    LaunchedEffect(drag.note, drag.folder) {
        if (!drag.active) return@LaunchedEffect
        var previousFrame = withFrameNanos { it }
        while (drag.active) {
            val frame = withFrameNanos { it }
            val seconds = ((frame - previousFrame) / 1_000_000_000f).coerceAtMost(0.05f)
            previousFrame = frame
            val x = drag.position.x + rootPosition.x
            val y = drag.position.y + rootPosition.y
            if (useTwoPaneListActive) {
                val targetBounds = if (drag.folder != null || folderPaneBounds.contains(Offset(x, y))) folderPaneBounds else notePaneBounds
                val amount = when {
                    !drag.moved -> 0f
                    y < targetBounds.top + scrollEdge -> -((targetBounds.top + scrollEdge - y) / scrollEdge).coerceIn(0f, 1f)
                    y > targetBounds.bottom - scrollEdge -> ((y - targetBounds.bottom + scrollEdge) / scrollEdge).coerceIn(0f, 1f)
                    else -> 0f
                }
                val deltaPx = amount * 900f * density.density * seconds
                if (targetBounds == folderPaneBounds) folderListState.scrollBy(deltaPx)
                else noteListState.scrollBy(deltaPx)
            } else {
                val amount = when {
                    !drag.moved -> 0f
                    y < gridBounds.top + scrollEdge -> -((gridBounds.top + scrollEdge - y) / scrollEdge).coerceIn(0f, 1f)
                    y > gridBounds.bottom - scrollEdge -> ((y - gridBounds.bottom + scrollEdge) / scrollEdge).coerceIn(0f, 1f)
                    else -> 0f
                }
                state.scrollBy(amount * 900f * density.density * seconds)
            }
        }
    }
    fun finishDrag() {
        val note = drag.note
        val draggedFolder = drag.folder
        val currentFolder = latestFolder
        val point = drag.position + rootPosition
        val onParent = currentFolder != null && parentBounds?.contains(point) == true
        val breadcrumbTarget = drag.breadcrumbDestination?.let { it.ifEmpty { null } }
        val onBreadcrumb = drag.breadcrumbDestination != null
        if (note != null && drag.moved && !latestWorking) {
            val destination = folderBounds.entries.firstOrNull { it.value.contains(point) }?.key
            when {
                onBreadcrumb -> model.moveNote(note.id, breadcrumbTarget)
                onParent -> model.moveNote(note.id, latestParent)
                destination != null -> model.moveNote(note.id, destination)
                currentFolder != drag.originFolder -> model.moveNote(note.id, currentFolder)
                drag.order != drag.initialOrder -> drag.order?.let { model.reorderNotes(currentFolder, it) }
            }
        } else if (draggedFolder != null && drag.moved && !latestWorking) {
            val destination = drag.destination?.takeIf { it != draggedFolder.id }
            when {
                onBreadcrumb && breadcrumbTarget != draggedFolder.id -> model.moveFolder(draggedFolder.id, breadcrumbTarget)
                onParent -> model.moveFolder(draggedFolder.id, latestParent)
                destination != null -> model.moveFolder(draggedFolder.id, destination)
                currentFolder != drag.originFolder && currentFolder != draggedFolder.id -> model.moveFolder(draggedFolder.id, currentFolder)
                drag.folderOrder != drag.initialFolderOrder -> drag.folderOrder?.let { model.reorderFolders(currentFolder, it) }
            }
        }
        drag.clear()
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().onGloballyPositioned { rootPosition = it.positionInRoot() }
        .pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDragStart = { point ->
                    if (!latestWorking) {
                        val rootPoint = point + rootPosition
                        val hit = noteBounds.entries.firstOrNull { it.value.contains(rootPoint) }
                        val note = latestVisible.firstOrNull { it.id == hit?.key }
                        if (note != null && hit != null) {
                            drag.note = note; drag.position = point; drag.grab = rootPoint - hit.value.topLeft
                            drag.width = hit.value.width; drag.originFolder = latestFolder
                            drag.initialOrder = latestVisible.map { it.id }; drag.order = drag.initialOrder
                            actionFolder = null; actionNote = note.id
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        } else {
                            val folderHit = folderBounds.entries.firstOrNull { it.value.contains(rootPoint) }
                            val targetFolder = latestFolders.firstOrNull { it.id == folderHit?.key }
                            if (targetFolder != null && folderHit != null) {
                                drag.folder = targetFolder; drag.position = point; drag.grab = rootPoint - folderHit.value.topLeft
                                drag.width = folderHit.value.width; drag.originFolder = latestFolder
                                drag.initialFolderOrder = latestFolders.map { it.id }; drag.folderOrder = drag.initialFolderOrder
                                actionNote = null; actionFolder = targetFolder.id
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                        }
                    }
                }, onDragEnd = ::finishDrag, onDragCancel = { drag.clear(); actionNote = null; actionFolder = null },
            ) { change, delta ->
                if (!drag.active) return@detectDragGesturesAfterLongPress
                change.consume(); drag.position += delta
                drag.movement += delta
                if (!drag.moved && drag.movement.getDistance() > touchSlop) {
                    drag.moved = true; actionNote = null; actionFolder = null
                }
                if (!drag.moved) return@detectDragGesturesAfterLongPress
                val point = drag.position + rootPosition
                val currentFolder = latestFolder
                val breadcrumbHit = breadcrumbBounds.entries.firstOrNull { it.value.contains(point) }?.key
                drag.breadcrumbDestination = breadcrumbHit
                drag.parentDrop = breadcrumbHit == null && currentFolder != null && parentBounds?.contains(point) == true
                if (drag.note != null) {
                    drag.destination = if (breadcrumbHit != null || drag.parentDrop) null else folderBounds.entries.firstOrNull { it.value.contains(point) }?.key
                    if (breadcrumbHit == null && !drag.parentDrop && drag.destination == null && currentFolder == drag.originFolder) {
                        val target = noteBounds.entries.firstOrNull { it.key != drag.note!!.id && it.value.contains(point) }?.key
                        val order = drag.order.orEmpty().toMutableList()
                        val from = order.indexOf(drag.note!!.id); val to = order.indexOf(target)
                        if (from >= 0 && to >= 0 && from != to) { order.add(to, order.removeAt(from)); drag.order = order }
                    }
                } else if (drag.folder != null) {
                    if (breadcrumbHit != null || drag.parentDrop) {
                        drag.destination = null
                    } else {
                        val hit = folderBounds.entries.firstOrNull { it.key != drag.folder!!.id && it.value.contains(point) }
                        if (hit == null) {
                            drag.destination = null
                        } else if (currentFolder != drag.originFolder) {
                            drag.destination = hit.key
                        } else {
                            val order = drag.folderOrder.orEmpty().toMutableList()
                            val from = order.indexOf(drag.folder!!.id)
                            val to = order.indexOf(hit.key)
                            when (resolveFolderDragAction(point, hit.value, latestGrid, from, to)) {
                                FolderDragAction.MOVE_INTO -> drag.destination = hit.key
                                FolderDragAction.REORDER -> {
                                    drag.destination = null
                                    order.add(to, order.removeAt(from))
                                    drag.folderOrder = order
                                }
                                FolderDragAction.NONE -> drag.destination = null
                            }
                        }
                    }
                }
            }
        }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val canGoParent = folder != null
                val parentDropActive = canGoParent && drag.parentDrop
                DisposableEffect(Unit) { onDispose { parentBounds = null } }
                Surface(
                    Modifier.onGloballyPositioned { parentBounds = it.boundsInRoot() },
                    shape = CircleShape,
                    color = when {
                        parentDropActive -> MaterialTheme.colorScheme.primaryContainer
                        canGoParent -> MaterialTheme.colorScheme.surfaceContainerLowest
                        else -> MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    border = BorderStroke(
                        if (parentDropActive) 2.5.dp else 1.dp,
                        when {
                            parentDropActive -> MaterialTheme.colorScheme.primary
                            canGoParent -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                        },
                    ),
                ) {
                    ToolAction(AppMessages.text(R.string.parent_folder_drop), ToolbarIcons.Back, canGoParent && !working) { onFolder(current?.parent) }
                }
                FolderBreadcrumbBar(
                    chain = remember(data.folders, folder) { data.breadcrumb(folder) },
                    enabled = !working,
                    dropTarget = drag.breadcrumbDestination,
                    onSegmentBounds = { key, rect -> if (rect == null) breadcrumbBounds.remove(key) else breadcrumbBounds[key] = rect },
                    onSelect = onFolder,
                    modifier = Modifier.weight(1f),
                )
                if (workspace.syncing) CircularProgressIndicator(Modifier.padding(horizontal = 4.dp).size(20.dp)
                    .semantics { contentDescription = AppMessages.text(R.string.operation_loading_library) }, strokeWidth = 2.dp)
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                    shadowElevation = 2.dp,
                ) {
                    Row(
                        Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Box {
                            val viewIcon = when {
                                !data.grid -> ToolbarIcons.List
                                data.compactGrid -> ToolbarIcons.CompactGrid
                                else -> ToolbarIcons.Grid
                            }
                            ToolAction(AppMessages.text(R.string.view_mode), viewIcon, !working) { viewMenu = true }
                            DropdownMenu(viewMenu, { viewMenu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                DropdownMenuItem(
                                    text = { Text(AppMessages.text(R.string.grid_view)) },
                                    onClick = { viewMenu = false; model.listViewMode(grid = true, compactGrid = false) },
                                    leadingIcon = { Icon(ToolbarIcons.Grid, null) },
                                    trailingIcon = { if (data.grid && !data.compactGrid) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                                )
                                DropdownMenuItem(
                                    text = { Text(AppMessages.text(R.string.compact_grid_view)) },
                                    onClick = { viewMenu = false; model.listViewMode(grid = true, compactGrid = true) },
                                    leadingIcon = { Icon(ToolbarIcons.CompactGrid, null) },
                                    trailingIcon = { if (data.grid && data.compactGrid) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                                )
                                DropdownMenuItem(
                                    text = { Text(AppMessages.text(R.string.list_view)) },
                                    onClick = { viewMenu = false; model.listViewMode(grid = false) },
                                    leadingIcon = { Icon(ToolbarIcons.List, null) },
                                    trailingIcon = { if (!data.grid) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                                )
                            }
                        }
                        ToolAction(AppMessages.text(R.string.settings), ToolbarIcons.Settings, !working, onClick = onSettings)
                        ConflictsButton(model, enabled = !working)
                    }
                }
            }
            library.error?.let {
                Surface(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = model::retryLibrary) { Text(AppMessages.text(R.string.retry)) }
                    }
                }
            }
            val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            val maxGridColumns = if (isLandscape) data.gridColumnsLandscape else data.gridColumnsPortrait
            val sectionDividerColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { gridBounds = it.boundsInRoot() },
                contentAlignment = Alignment.TopCenter,
            ) {
                val twoPaneList = shouldUseTwoPaneList(
                    isGrid = data.grid,
                    availableWidthDp = maxWidth.value,
                    hasFolders = folders.isNotEmpty(),
                )
                SideEffect { useTwoPaneListActive = twoPaneList }
                if (twoPaneList) {
                    val paneContainerWidth = minOf(maxWidth.value, 1280f)
                    val folderPaneWidth = calculateFolderPaneWidthDp(paneContainerWidth).dp
                    Row(
                        Modifier.widthIn(max = 1280.dp).fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Box(
                            Modifier.width(folderPaneWidth).fillMaxHeight()
                                .onGloballyPositioned { folderPaneBounds = it.boundsInRoot() },
                        ) {
                            LazyColumn(
                                state = folderListState,
                                userScrollEnabled = !drag.active,
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                contentPadding = PaddingValues(top = 6.dp, bottom = 152.dp, end = 8.dp),
                            ) {
                                item(key = "folder_sort_bar") {
                                    FolderSortRow(
                                        currentSort = data.folderSortFor(folder),
                                        working = working,
                                        expanded = folderSortMenu,
                                        onExpand = { folderSortMenu = true },
                                        onDismiss = { folderSortMenu = false },
                                        onSelect = { model.sortFolders(folder, it) },
                                    )
                                }
                                items(folders, key = { "folder:${it.id}" }) { entry ->
                                    DisposableEffect(folder, entry.id) { onDispose { folderBounds.remove(entry.id) } }
                                    FolderTile(entry, grid = false, working = working, drop = drag.destination == entry.id,
                                        modifier = Modifier.onGloballyPositioned { folderBounds[entry.id] = it.boundsInRoot() }
                                            .graphicsLayer { alpha = if (drag.moved && drag.folder?.id == entry.id) 0.25f else 1f },
                                        menu = actionFolder == entry.id, onMenu = { actionNote = null; actionFolder = entry.id }, onDismissMenu = { actionFolder = null },
                                        onOpen = { onFolder(entry.id) }, onRename = { renameFolder = entry }, onColor = { colorFolder = entry },
                                        onDelete = { model.deleteFolder(entry.id) }, canDelete = data.folders.none { it.parent == entry.id } && entry.id !in data.locations.values)
                                }
                            }
                            ListScrollIndicator(folderListState, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(4.dp))
                        }
                        VerticalDivider(
                            modifier = Modifier.fillMaxHeight().padding(top = 6.dp, bottom = 24.dp),
                            thickness = 1.5.dp,
                            color = sectionDividerColor,
                        )
                        Box(
                            Modifier.weight(1f).fillMaxHeight()
                                .onGloballyPositioned { notePaneBounds = it.boundsInRoot() },
                        ) {
                            LazyColumn(
                                state = noteListState,
                                userScrollEnabled = !drag.active,
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                contentPadding = PaddingValues(top = 6.dp, bottom = 152.dp, end = 8.dp),
                            ) {
                                if (visible.isNotEmpty()) {
                                    item(key = "note_sort_bar") {
                                        NoteSortRow(
                                            currentSort = data.sortFor(folder),
                                            working = working,
                                            expanded = noteSortMenu,
                                            onExpand = { noteSortMenu = true },
                                            onDismiss = { noteSortMenu = false },
                                            onSelect = { model.sortNotes(folder, it) },
                                        )
                                    }
                                }
                                items(visible, key = { it.id }) { note ->
                                    DisposableEffect(folder, note.id) { onDispose { noteBounds.remove(note.id) } }
                                    NoteTile(note, grid = false, compactGrid = false, working = working, model = model,
                                        modifier = Modifier.onGloballyPositioned { noteBounds[note.id] = it.boundsInRoot() }
                                            .graphicsLayer { alpha = if (drag.moved && drag.note?.id == note.id) 0.25f else 1f },
                                        menu = actionNote == note.id, onMenu = { actionFolder = null; actionNote = note.id }, onDismissMenu = { actionNote = null },
                                        onRename = { rename = note }, onDelete = { delete = note }, onExport = { exportId = note.id })
                                }
                            }
                            ListScrollIndicator(noteListState, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(4.dp))
                        }
                    }
                } else {
                    LazyVerticalGrid(columns = if (data.grid) MaxColumnsGridCells(maxGridColumns) else GridCells.Fixed(1), state = state,
                        userScrollEnabled = !drag.active,
                        modifier = Modifier.widthIn(max = if (data.grid) 1600.dp else 840.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(if (data.grid) 8.dp else 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(top = 6.dp, bottom = 152.dp, end = 8.dp)) {
                        if (folders.isNotEmpty()) {
                            item(key = "folder_sort_bar", span = { GridItemSpan(maxLineSpan) }) {
                                FolderSortRow(
                                    currentSort = data.folderSortFor(folder),
                                    working = working,
                                    expanded = folderSortMenu,
                                    onExpand = { folderSortMenu = true },
                                    onDismiss = { folderSortMenu = false },
                                    onSelect = { model.sortFolders(folder, it) },
                                )
                            }
                        }
                        items(folders, key = { "folder:${it.id}" }) { entry ->
                            DisposableEffect(folder, entry.id) { onDispose { folderBounds.remove(entry.id) } }
                            FolderTile(entry, data.grid, working, drag.destination == entry.id,
                                Modifier.onGloballyPositioned { folderBounds[entry.id] = it.boundsInRoot() }
                                    .graphicsLayer { alpha = if (drag.moved && drag.folder?.id == entry.id) 0.25f else 1f },
                                menu = actionFolder == entry.id, onMenu = { actionNote = null; actionFolder = entry.id }, onDismissMenu = { actionFolder = null },
                                onOpen = { onFolder(entry.id) }, onRename = { renameFolder = entry }, onColor = { colorFolder = entry },
                                onDelete = { model.deleteFolder(entry.id) }, canDelete = data.folders.none { it.parent == entry.id } && entry.id !in data.locations.values)
                        }
                        if (visible.isNotEmpty()) {
                            item(key = "note_section_header", span = { GridItemSpan(maxLineSpan) }) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (folders.isNotEmpty()) {
                                        HorizontalDivider(
                                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                            thickness = 1.5.dp,
                                            color = sectionDividerColor,
                                        )
                                    }
                                    NoteSortRow(
                                        currentSort = data.sortFor(folder),
                                        working = working,
                                        expanded = noteSortMenu,
                                        onExpand = { noteSortMenu = true },
                                        onDismiss = { noteSortMenu = false },
                                        onSelect = { model.sortNotes(folder, it) },
                                    )
                                }
                            }
                        }
                        items(visible, key = { it.id }) { note ->
                            DisposableEffect(folder, note.id) { onDispose { noteBounds.remove(note.id) } }
                            NoteTile(note, data.grid, data.compactGrid, working, model,
                                Modifier.onGloballyPositioned { noteBounds[note.id] = it.boundsInRoot() }
                                    .graphicsLayer { alpha = if (drag.moved && drag.note?.id == note.id) 0.25f else 1f },
                                menu = actionNote == note.id, onMenu = { actionFolder = null; actionNote = note.id }, onDismissMenu = { actionNote = null },
                                onRename = { rename = note }, onDelete = { delete = note }, onExport = { exportId = note.id })
                        }
                        if (folders.isEmpty() && visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                            Column(
                                Modifier.fillMaxWidth().padding(vertical = 64.dp, horizontal = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Surface(
                                    Modifier.size(56.dp),
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(ToolbarIcons.Paper, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
                                    }
                                }
                                Text(
                                    AppMessages.text(R.string.empty_library),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    GridScrollIndicator(state, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(4.dp))
                }
            }
        }
        Column(
            Modifier.align(Alignment.BottomEnd).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val folderFabShape = RoundedCornerShape(14.dp)
            Surface(
                Modifier.size(44.dp).shadow(6.dp, folderFabShape, clip = false).clip(folderFabShape).clickable(
                    enabled = !working,
                    onClick = { create = "folder" },
                ).semantics { contentDescription = AppMessages.text(R.string.create_folder) },
                shape = folderFabShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) { Icon(ToolbarIcons.CreateFolder, null, Modifier.size(22.dp)) }
            }
            val fabShape = RoundedCornerShape(18.dp)
            Surface(
                Modifier.size(60.dp).shadow(8.dp, fabShape, clip = false).clip(fabShape).clickable(
                    enabled = !working,
                    onClick = { create = "note" },
                ).semantics { contentDescription = AppMessages.text(R.string.create_note_description) },
                shape = fabShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Box(contentAlignment = Alignment.Center) { Icon(ToolbarIcons.Add, null, Modifier.size(26.dp)) }
            }
        }
        drag.note?.takeIf { drag.moved }?.let { note ->
            val width = with(density) { drag.width.toDp() }
            Surface(
                Modifier.offset { IntOffset((drag.position.x - drag.grab.x).roundToInt(), (drag.position.y - drag.grab.y).roundToInt()) }
                    .width(width).semantics { contentDescription = AppMessages.text(R.string.dragging_note) }.graphicsLayer { alpha = 0.45f; scaleX = 1.02f; scaleY = 1.02f },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = null,
                shadowElevation = 4.dp,
            ) {
                when {
                    data.grid && data.compactGrid -> Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                        Thumbnail(note, model, Modifier.fillMaxSize())
                        CompactThumbnailScrim(Modifier.align(Alignment.BottomCenter))
                        Text(
                            note.title,
                            Modifier.align(Alignment.BottomStart).padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    data.grid -> Column {
                        Thumbnail(note, model, Modifier.fillMaxWidth().aspectRatio(1f))
                        Text(
                            note.title,
                            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    else -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Thumbnail(note, model, Modifier.size(84.dp))
                        Text(
                            note.title,
                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        drag.folder?.takeIf { drag.moved }?.let { entry ->
            val width = with(density) { drag.width.toDp() }
            val color = Color(entry.color)
            val text = if (((entry.color ushr 16) and 255) * 299 + ((entry.color ushr 8) and 255) * 587 + (entry.color and 255) * 114 > 150000) Color(0xFF202B33) else Color.White
            Surface(
                Modifier.offset { IntOffset((drag.position.x - drag.grab.x).roundToInt(), (drag.position.y - drag.grab.y).roundToInt()) }
                    .width(width).then(if (data.grid) Modifier.aspectRatio(1.15f) else Modifier)
                    .semantics { contentDescription = AppMessages.text(R.string.dragging_folder) }
                    .graphicsLayer { alpha = 0.45f; scaleX = 1.02f; scaleY = 1.02f },
                shape = if (data.grid) folderShape else RoundedCornerShape(16.dp),
                color = if (data.grid) color else MaterialTheme.colorScheme.surfaceContainerLowest,
                contentColor = if (data.grid) text else MaterialTheme.colorScheme.onSurface,
                border = null,
                shadowElevation = 4.dp,
            ) {
                if (data.grid) Box {
                    Box(Modifier.fillMaxWidth().fillMaxHeight(0.65f).align(Alignment.BottomCenter).background(text.copy(alpha = 0.07f), RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)))
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(entry.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                } else Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(Modifier.size(36.dp), shape = RoundedCornerShape(10.dp), color = color.copy(alpha = 0.16f)) {
                        Box(contentAlignment = Alignment.Center) { Icon(ToolbarIcons.Folder, null, Modifier.size(20.dp), tint = color) }
                    }
                    Text(entry.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    create?.let { kind -> NameDialog(if (kind == "folder") AppMessages.text(R.string.new_folder) else AppMessages.text(R.string.new_note), "", folder = kind == "folder", onDismiss = { create = null }) {
        create = null; if (kind == "folder") model.createFolder(it, folder) else model.createNote(it, folder)
    } }
    rename?.let { note -> NameDialog(AppMessages.text(R.string.rename_note), "", { rename = null }) { rename = null; model.renameNote(note.id, it) } }
    renameFolder?.let { entry -> NameDialog(AppMessages.text(R.string.rename_folder), "", folder = true, onDismiss = { renameFolder = null }) { renameFolder = null; model.renameFolder(entry.id, it) } }
    notes.firstOrNull { it.id == exportId }?.let { note -> NoteOptionsDialog(model, note.id, note.title, onDismiss = { exportId = null }) }
    colorFolder?.let { entry -> FolderColorDialog(entry.color, !working, onSelect = { model.folderColor(entry.id, it); colorFolder = null }) { colorFolder = null } }
    delete?.let { note -> AlertDialog(onDismissRequest = { delete = null }, shape = RoundedCornerShape(20.dp),
        title = { Text(AppMessages.text(R.string.confirm_delete, note.title)) },
        text = { Text(AppMessages.text(R.string.delete_note_help)) },
        confirmButton = { TextButton(onClick = { delete = null; model.deleteNote(note.id) }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(AppMessages.text(R.string.delete)) } },
        dismissButton = { TextButton(onClick = { delete = null }) { Text(AppMessages.text(R.string.discard)) } }) }
}

@Composable
private fun SortChipRow(
    label: String,
    contentDescriptionText: String,
    isManual: Boolean,
    descending: Boolean,
    working: Boolean,
    expanded: Boolean,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
    menuContent: @Composable ColumnScope.() -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            Surface(
                onClick = onExpand,
                enabled = !working,
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                modifier = Modifier.semantics { contentDescription = contentDescriptionText },
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!isManual) {
                        Icon(
                            if (descending) ToolbarIcons.ArrowDown else ToolbarIcons.ArrowUp,
                            null,
                            Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = onDismiss,
                shape = RoundedCornerShape(14.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                content = menuContent,
            )
        }
    }
}

@Composable
private fun FolderSortRow(
    currentSort: FolderSort,
    working: Boolean,
    expanded: Boolean,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
    onSelect: (FolderSort) -> Unit,
) {
    SortChipRow(
        label = currentSort.fieldLabel,
        contentDescriptionText = AppMessages.text(R.string.folder_sort_order, currentSort.fieldLabel),
        isManual = currentSort == FolderSort.MANUAL,
        descending = currentSort.descending,
        working = working,
        expanded = expanded,
        onExpand = onExpand,
        onDismiss = onDismiss,
    ) {
        DropdownMenuItem(
            text = { Text(if (currentSort == FolderSort.MANUAL) AppMessages.text(R.string.manual_order) else if (currentSort.descending) AppMessages.text(R.string.descending) else AppMessages.text(R.string.ascending)) },
            onClick = { onSelect(currentSort.direction(!currentSort.descending)) },
            enabled = !working && currentSort != FolderSort.MANUAL,
            leadingIcon = { Icon(if (currentSort == FolderSort.MANUAL) ToolbarIcons.Sort else if (currentSort.descending) ToolbarIcons.ArrowDown else ToolbarIcons.ArrowUp, null) },
        )
        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        listOf(FolderSort.NAME_ASC, FolderSort.MANUAL).forEach { sort ->
            val selected = if (sort == FolderSort.MANUAL) currentSort == FolderSort.MANUAL else currentSort != FolderSort.MANUAL
            DropdownMenuItem(
                text = { Text(sort.fieldLabel) },
                onClick = { onDismiss(); onSelect(sort.direction(currentSort.descending)) },
                trailingIcon = { if (selected) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
            )
        }
    }
}

@Composable
private fun NoteSortRow(
    currentSort: NoteSort,
    working: Boolean,
    expanded: Boolean,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
    onSelect: (NoteSort) -> Unit,
) {
    SortChipRow(
        label = currentSort.fieldLabel,
        contentDescriptionText = AppMessages.text(R.string.note_sort_order, currentSort.fieldLabel),
        isManual = currentSort == NoteSort.MANUAL,
        descending = currentSort.descending,
        working = working,
        expanded = expanded,
        onExpand = onExpand,
        onDismiss = onDismiss,
    ) {
        DropdownMenuItem(
            text = { Text(if (currentSort == NoteSort.MANUAL) AppMessages.text(R.string.manual_order) else if (currentSort.descending) AppMessages.text(R.string.descending) else AppMessages.text(R.string.ascending)) },
            onClick = { onSelect(currentSort.direction(!currentSort.descending)) },
            enabled = !working && currentSort != NoteSort.MANUAL,
            leadingIcon = { Icon(if (currentSort == NoteSort.MANUAL) ToolbarIcons.Sort else if (currentSort.descending) ToolbarIcons.ArrowDown else ToolbarIcons.ArrowUp, null) },
        )
        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        listOf(NoteSort.NAME_ASC, NoteSort.CREATED_ASC, NoteSort.UPDATED_ASC, NoteSort.MANUAL).forEach { sort ->
            DropdownMenuItem(
                text = { Text(sort.fieldLabel) },
                onClick = { onDismiss(); onSelect(sort.direction(currentSort.descending)) },
                trailingIcon = { if (currentSort.field == sort.field) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
            )
        }
    }
}

@Composable
private fun FolderBreadcrumbBar(
    chain: List<NoteFolder>,
    enabled: Boolean,
    dropTarget: String?,
    onSegmentBounds: (String, Rect?) -> Unit,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    val segments: List<Pair<String?, String>> = remember(chain) {
        buildList {
            add(null to "root")
            chain.forEach { add(it.id to it.name) }
        }
    }
    LaunchedEffect(chain) { scroll.scrollTo(scroll.maxValue) }
    Row(
        modifier = modifier.horizontalScroll(scroll),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val textStyle = MaterialTheme.typography.titleLarge.copy(fontSize = 21.sp, lineHeight = 26.sp)
        segments.forEachIndexed { index, (targetId, label) ->
            val isCurrent = index == segments.lastIndex
            val key = targetId.orEmpty()
            val isDropTarget = !isCurrent && dropTarget == key
            Text(
                text = "/",
                style = textStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
            if (isCurrent) {
                Text(
                    text = label,
                    style = textStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
                )
            } else {
                DisposableEffect(chain, key) { onDispose { onSegmentBounds(key, null) } }
                Text(
                    text = label,
                    style = textStyle.copy(fontWeight = FontWeight.Medium),
                    color = if (isDropTarget || enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier
                        .onGloballyPositioned { onSegmentBounds(key, it.boundsInRoot()) }
                        .clip(RoundedCornerShape(10.dp))
                        .then(
                            if (isDropTarget) {
                                Modifier
                                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(10.dp))
                                    .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp))
                            } else Modifier,
                        )
                        .clickable(enabled = enabled) { onSelect(targetId) }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
    }
}

private val folderShape = GenericShape { size, _ ->
    val w = size.width; val h = size.height; val r = w * 0.04f
    moveTo(r, h * 0.06f); lineTo(w * 0.35f, h * 0.06f)
    quadraticTo(w * 0.39f, h * 0.06f, w * 0.43f, h * 0.15f)
    lineTo(w - r, h * 0.15f); quadraticTo(w, h * 0.15f, w, h * 0.15f + r)
    lineTo(w, h - r); quadraticTo(w, h, w - r, h)
    lineTo(r, h); quadraticTo(0f, h, 0f, h - r)
    lineTo(0f, h * 0.06f + r); quadraticTo(0f, h * 0.06f, r, h * 0.06f); close()
}

@Composable
private fun FolderTile(entry: NoteFolder, grid: Boolean, working: Boolean, drop: Boolean, modifier: Modifier,
    menu: Boolean, onMenu: () -> Unit, onDismissMenu: () -> Unit,
    onOpen: () -> Unit, onRename: () -> Unit, onColor: () -> Unit, onDelete: () -> Unit, canDelete: Boolean) {
    val color = Color(entry.color)
    val text = if (((entry.color ushr 16) and 255) * 299 + ((entry.color ushr 8) and 255) * 587 + (entry.color and 255) * 114 > 150000) Color(0xFF202B33) else Color.White
    Surface(
        onClick = onOpen,
        enabled = !working,
        modifier = modifier.fillMaxWidth().semantics {
            contentDescription = AppMessages.text(R.string.folder_description, entry.name)
            if (!working) onLongClick(AppMessages.text(R.string.folder_actions)) { onMenu(); true }
        }.then(if (grid) Modifier.aspectRatio(1.15f) else Modifier),
        shape = if (grid) folderShape else RoundedCornerShape(16.dp),
        color = when {
            grid -> color
            drop -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.surfaceContainerLowest
        },
        contentColor = if (grid) text else MaterialTheme.colorScheme.onSurface,
        border = when {
            drop -> BorderStroke(3.dp, MaterialTheme.colorScheme.primary)
            !grid -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
            else -> null
        },
        shadowElevation = if (grid) 2.dp else 0.dp,
    ) {
        @Composable fun Menu() {
            Box {
                // Keep the held pointer in the grid so it can continue into a drag.
                DropdownMenu(menu && !working, onDismissMenu, properties = PopupProperties(focusable = false), shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    DropdownMenuItem({ Text(AppMessages.text(R.string.rename)) }, { onDismissMenu(); onRename() })
                    DropdownMenuItem({ Text(AppMessages.text(R.string.change_color)) }, { onDismissMenu(); onColor() })
                    DropdownMenuItem(
                        { Text(AppMessages.text(R.string.delete), color = if (canDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)) },
                        { onDismissMenu(); onDelete() },
                        enabled = canDelete,
                    )
                }
            }
        }
        if (grid) Box {
            Box(Modifier.fillMaxWidth().fillMaxHeight(0.65f).align(Alignment.BottomCenter).background(text.copy(alpha = 0.07f), RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)))
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(entry.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 2, overflow = TextOverflow.Ellipsis); Menu()
            }
            if (drop) {
                Text(AppMessages.text(R.string.move_here), Modifier.align(Alignment.Center), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
                Box(Modifier.matchParentSize().border(3.dp, MaterialTheme.colorScheme.primary, folderShape))
            }
        } else Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(Modifier.size(36.dp), shape = RoundedCornerShape(10.dp), color = color.copy(alpha = 0.16f)) {
                Box(contentAlignment = Alignment.Center) { Icon(ToolbarIcons.Folder, null, Modifier.size(20.dp), tint = color) }
            }
            Text(entry.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (drop) Text(AppMessages.text(R.string.move_here), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.primary)
            Menu()
        }
    }
}

@Composable
private fun CompactThumbnailScrim(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .fillMaxHeight(0.66f)
            .background(
                Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to Color.Transparent,
                        0.30f to Color.Black.copy(alpha = 0.34f),
                        0.68f to Color.Black.copy(alpha = 0.72f),
                        1.0f to Color.Black.copy(alpha = 0.88f),
                    ),
                ),
            ),
    )
}

@Composable
private fun NoteTile(note: NoteSummary, grid: Boolean, compactGrid: Boolean, working: Boolean, model: EditorViewModel, modifier: Modifier,
    menu: Boolean, onMenu: () -> Unit, onDismissMenu: () -> Unit,
    onRename: () -> Unit, onDelete: () -> Unit, onExport: () -> Unit) {
    Surface(
        onClick = { model.openNote(note.id) },
        enabled = !working,
        modifier = modifier.fillMaxWidth().semantics {
            if (!working) onLongClick(AppMessages.text(R.string.note_actions)) { onMenu(); true }
        },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
        shadowElevation = 1.dp,
    ) {
        @Composable fun NoteMenu() {
            Box {
                // Keep the held pointer in the grid so it can continue into a drag.
                DropdownMenu(menu && !working, onDismissMenu, properties = PopupProperties(focusable = false), shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    DropdownMenuItem({ Text(AppMessages.text(R.string.rename)) }, { onDismissMenu(); onRename() }, enabled = note.problem == null)
                    DropdownMenuItem({ Text(AppMessages.text(R.string.export)) }, { onDismissMenu(); onExport() }, enabled = note.problem == null)
                    DropdownMenuItem({ Text(AppMessages.text(R.string.delete), color = MaterialTheme.colorScheme.error) }, { onDismissMenu(); onDelete() })
                }
            }
        }
        @Composable fun Details(modifier: Modifier, overThumbnail: Boolean) {
            val titleColor = if (overThumbnail) Color.White else MaterialTheme.colorScheme.onSurface
            val metaColor = if (overThumbnail) Color.White.copy(alpha = 0.86f) else MaterialTheme.colorScheme.onSurfaceVariant
            val errorColor = if (overThumbnail) Color(0xFFFFB4AB) else MaterialTheme.colorScheme.error
            val titleSize = when {
                overThumbnail -> 17.sp
                grid -> 17.sp
                else -> 18.sp
            }
            val titleLineHeight = when {
                overThumbnail -> 20.sp
                grid -> 21.sp
                else -> 22.sp
            }
            val metaFontSize = if (overThumbnail) 10.sp else 10.5.sp
            val metaLineHeight = if (overThumbnail) 12.5.sp else 13.sp
            val horizontalPad = if (grid) 10.dp else 12.dp
            val verticalPad = if (overThumbnail) 8.dp else 7.dp
            Column(
                modifier.padding(horizontal = horizontalPad, vertical = verticalPad),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        note.title,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = titleSize,
                            lineHeight = titleLineHeight,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = titleColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    NoteMenu()
                }
                if (note.provisional) {
                    if (overThumbnail) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                        ) {
                            Text(
                                AppMessages.text(R.string.note_provisional),
                                Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp, lineHeight = 12.sp),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    } else {
                        Text(
                            AppMessages.text(R.string.note_provisional),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Timestamp(note.createdAt, ToolbarIcons.Created, AppMessages.text(R.string.created_time), metaColor, metaFontSize, metaLineHeight)
                    Timestamp(note.updatedAt, ToolbarIcons.Updated, AppMessages.text(R.string.updated_time), metaColor, metaFontSize, metaLineHeight)
                }
                note.problem?.let {
                    Text(
                        it,
                        color = errorColor,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = metaFontSize, lineHeight = metaLineHeight),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        when {
            grid && compactGrid -> Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                Thumbnail(note, model, Modifier.fillMaxSize())
                CompactThumbnailScrim(Modifier.align(Alignment.BottomCenter))
                Details(Modifier.align(Alignment.BottomStart).fillMaxWidth(), overThumbnail = true)
            }
            grid -> Column {
                Thumbnail(note, model, Modifier.fillMaxWidth().aspectRatio(1f))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Details(Modifier.fillMaxWidth(), overThumbnail = false)
            }
            else -> Row(Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                Thumbnail(note, model, Modifier.size(84.dp))
                VerticalDivider(Modifier.fillMaxHeight(), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Details(Modifier.weight(1f), overThumbnail = false)
            }
        }
    }
}

@Composable
private fun Timestamp(
    time: Long,
    icon: ImageVector,
    label: String,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    fontSize: TextUnit = 10.5.sp,
    lineHeight: TextUnit = 13.sp,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = label }) {
        Icon(icon, null, Modifier.size(11.dp), tint = color.copy(alpha = color.alpha * 0.85f))
        Text(
            noteDate.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = fontSize, lineHeight = lineHeight),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Thumbnail(note: NoteSummary, model: EditorViewModel, modifier: Modifier) {
    val bitmap by produceState<Bitmap?>(null, note.id, note.updatedAt) { value = model.thumbnail(note.id) }
    Box(modifier.background(Color(note.paper.color))) {
        bitmap?.let { Image(it.asImageBitmap(), AppMessages.text(R.string.note_thumbnail, note.title), Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

@Composable
internal fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, folder: Boolean = false, onConfirm: (String) -> Unit) {
    var value by remember(title, initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        title = { Text(title, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)) },
        text = {
            OutlinedTextField(
                value,
                { value = it.take(120) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text(if (folder) AppMessages.text(R.string.new_folder) else AppMessages.text(R.string.untitled)) },
            )
        },
        confirmButton = {
            FilledTonalButton(onClick = { onConfirm(value.trim().ifEmpty { if (folder) AppMessages.text(R.string.new_folder) else AppMessages.text(R.string.untitled) }) }) {
                Text(AppMessages.text(R.string.apply))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(AppMessages.text(R.string.discard)) } },
    )
}
