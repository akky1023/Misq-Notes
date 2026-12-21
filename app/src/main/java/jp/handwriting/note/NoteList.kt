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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.handwriting.note.editor.*
import jp.handwriting.note.storage.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val noteDate = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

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
    var position by mutableStateOf(Offset.Zero)
    var grab by mutableStateOf(Offset.Zero)
    var width by mutableFloatStateOf(0f)
    var order by mutableStateOf<List<String>?>(null)
    var destination by mutableStateOf<String?>(null)
    var initialOrder = emptyList<String>()
    var movement = Offset.Zero
    var moved = false
    fun clear() { note = null; order = null; destination = null; movement = Offset.Zero; moved = false }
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
    var sortMenu by remember { mutableStateOf(false) }
    var actionNote by remember(folder) { mutableStateOf<String?>(null) }
    val current = data.folders.firstOrNull { it.id == folder }
    LaunchedEffect(data.folders, working, folder) { if (!working && folder != null && current == null) onFolder(null) }
    BackHandler(folder != null) { onFolder(current?.parent) }
    BackHandler(actionNote != null) { actionNote = null }
    val folders = remember(data.folders, folder) { data.folders.filter { it.parent == folder }.sortedBy { it.name } }
    val sorted = remember(data.locations, data.sortFor(folder), data.orders[folder.orEmpty()], notes, folder) {
        data.sorted(notes, folder)
    }
    val drag = remember(folder) { NoteDrag() }
    val dragOrder = drag.order
    val visible = remember(dragOrder, sorted) {
        dragOrder?.let { order ->
            val ranks = order.withIndex().associate { it.value to it.index }
            sorted.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }
        } ?: sorted
    }
    val latestVisible by rememberUpdatedState(visible)
    val noteBounds = remember(folder) { mutableMapOf<String, Rect>() }
    val folderBounds = remember(folder) { mutableMapOf<String, Rect>() }
    var rootPosition by remember { mutableStateOf(Offset.Zero) }
    var gridBounds by remember { mutableStateOf(Rect.Zero) }
    val state = rememberLazyGridState()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scrollEdge = with(density) { 64.dp.toPx() }
    val touchSlop = androidx.compose.ui.platform.LocalViewConfiguration.current.touchSlop
    val latestWorking by rememberUpdatedState(working)
    LaunchedEffect(folder) { state.scrollToItem(0) }
    LaunchedEffect(drag.note) {
        if (drag.note == null) return@LaunchedEffect
        var previousFrame = withFrameNanos { it }
        while (drag.note != null) {
            val frame = withFrameNanos { it }
            val seconds = ((frame - previousFrame) / 1_000_000_000f).coerceAtMost(0.05f)
            previousFrame = frame
            val y = drag.position.y + rootPosition.y
            val amount = when {
                !drag.moved -> 0f
                y < gridBounds.top + scrollEdge -> -((gridBounds.top + scrollEdge - y) / scrollEdge).coerceIn(0f, 1f)
                y > gridBounds.bottom - scrollEdge -> ((y - gridBounds.bottom + scrollEdge) / scrollEdge).coerceIn(0f, 1f)
                else -> 0f
            }
            state.scrollBy(amount * 900f * density.density * seconds)
        }
    }
    fun finishDrag() {
        val note = drag.note
        if (note != null && drag.moved && !latestWorking) {
            val destination = folderBounds.entries.firstOrNull { it.value.contains(drag.position + rootPosition) }?.key
            if (destination != null) model.moveNote(note.id, destination.ifEmpty { null })
            else if (drag.order != drag.initialOrder) drag.order?.let { model.reorderNotes(folder, it) }
        }
        drag.clear()
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().onGloballyPositioned { rootPosition = it.positionInRoot() }
        .pointerInput(folder) {
            detectDragGesturesAfterLongPress(
                onDragStart = { point ->
                    if (!latestWorking) {
                        val hit = noteBounds.entries.firstOrNull { it.value.contains(point + rootPosition) }
                        val note = latestVisible.firstOrNull { it.id == hit?.key }
                        if (note != null && hit != null) {
                            drag.note = note; drag.position = point; drag.grab = point + rootPosition - hit.value.topLeft
                            drag.width = hit.value.width; drag.initialOrder = latestVisible.map { it.id }; drag.order = drag.initialOrder
                            actionNote = note.id
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                    }
                }, onDragEnd = ::finishDrag, onDragCancel = { drag.clear(); actionNote = null },
            ) { change, delta ->
                if (drag.note == null) return@detectDragGesturesAfterLongPress
                change.consume(); drag.position += delta
                drag.movement += delta
                if (!drag.moved && drag.movement.getDistance() > touchSlop) {
                    drag.moved = true; actionNote = null
                }
                if (!drag.moved) return@detectDragGesturesAfterLongPress
                val point = drag.position + rootPosition
                drag.destination = folderBounds.entries.firstOrNull { it.value.contains(point) }?.key
                if (drag.destination == null) {
                    val target = noteBounds.entries.firstOrNull { it.key != drag.note!!.id && it.value.contains(point) }?.key
                    val order = drag.order.orEmpty().toMutableList()
                    val from = order.indexOf(drag.note!!.id); val to = order.indexOf(target)
                    if (from >= 0 && to >= 0 && from != to) { order.add(to, order.removeAt(from)); drag.order = order }
                }
            }
        }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (folder != null) {
                    val parent = current?.parent.orEmpty()
                    DisposableEffect(parent) { onDispose { folderBounds.remove(parent) } }
                    Surface(
                        Modifier.onGloballyPositioned { folderBounds[parent] = it.boundsInRoot() },
                        shape = CircleShape,
                        color = if (drag.destination == parent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = BorderStroke(1.dp, if (drag.destination == parent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                    ) {
                        ToolAction(AppMessages.text(R.string.parent_folder_drop), ToolbarIcons.Back, !working) { onFolder(current?.parent) }
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        current?.name ?: AppMessages.text(R.string.notes),
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (current != null) {
                        Text(
                            data.path(current.id),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
                            ToolAction(AppMessages.text(R.string.sort_order, data.sortFor(folder).fieldLabel), ToolbarIcons.Sort, !working) { sortMenu = true }
                            DropdownMenu(sortMenu, { sortMenu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                val currentSort = data.sortFor(folder)
                                DropdownMenuItem(
                                    text = { Text(if (currentSort == NoteSort.MANUAL) AppMessages.text(R.string.manual_order) else if (currentSort.descending) AppMessages.text(R.string.descending) else AppMessages.text(R.string.ascending)) },
                                    onClick = { model.sortNotes(folder, currentSort.direction(!currentSort.descending)) },
                                    enabled = !working && currentSort != NoteSort.MANUAL,
                                    leadingIcon = { Icon(if (currentSort == NoteSort.MANUAL) ToolbarIcons.Sort else if (currentSort.descending) ToolbarIcons.ArrowDown else ToolbarIcons.ArrowUp, null) },
                                )
                                HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                                listOf(NoteSort.NAME_ASC, NoteSort.CREATED_ASC, NoteSort.UPDATED_ASC, NoteSort.MANUAL).forEach { sort ->
                                    DropdownMenuItem({ Text(sort.fieldLabel) }, { sortMenu = false; model.sortNotes(folder, sort.direction(data.sortFor(folder).descending)) },
                                        trailingIcon = { if (data.sortFor(folder).field == sort.field) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) })
                                }
                            }
                        }
                        ToolAction(if (data.grid) AppMessages.text(R.string.list_view) else AppMessages.text(R.string.grid_view), if (data.grid) ToolbarIcons.List else ToolbarIcons.Grid, !working) { model.listGrid(!data.grid) }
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
            Box(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { gridBounds = it.boundsInRoot() }, contentAlignment = Alignment.TopCenter) {
                LazyVerticalGrid(columns = if (data.grid) MaxColumnsGridCells(maxGridColumns) else GridCells.Fixed(1), state = state,
                    userScrollEnabled = drag.note == null,
                    modifier = Modifier.widthIn(max = if (data.grid) 1600.dp else 840.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(top = 16.dp, bottom = 152.dp, end = 8.dp)) {
                    items(folders, key = { "folder:${it.id}" }) { entry ->
                        DisposableEffect(entry.id) { onDispose { folderBounds.remove(entry.id) } }
                        FolderTile(entry, data.grid, working, drag.destination == entry.id,
                            Modifier.onGloballyPositioned { folderBounds[entry.id] = it.boundsInRoot() },
                            onOpen = { onFolder(entry.id) }, onRename = { renameFolder = entry }, onColor = { colorFolder = entry },
                            onDelete = { model.deleteFolder(entry.id) }, canDelete = data.folders.none { it.parent == entry.id } && entry.id !in data.locations.values)
                    }
                    items(visible, key = { it.id }) { note ->
                        DisposableEffect(note.id) { onDispose { noteBounds.remove(note.id) } }
                        NoteTile(note, data.grid, working, model,
                            Modifier.onGloballyPositioned { noteBounds[note.id] = it.boundsInRoot() }
                                .graphicsLayer { alpha = if (drag.moved && drag.note?.id == note.id) 0.25f else 1f },
                            menu = actionNote == note.id, onMenu = { actionNote = note.id }, onDismissMenu = { actionNote = null },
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
                    .width(width).semantics { contentDescription = AppMessages.text(R.string.dragging_note) }.graphicsLayer { alpha = 0.85f; scaleX = 1.02f; scaleY = 1.02f },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
                shadowElevation = 14.dp,
            ) {
                if (data.grid) Column { Thumbnail(note, model, Modifier.fillMaxWidth().aspectRatio(1f)); Text(note.title, Modifier.padding(12.dp), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium), maxLines = 2, overflow = TextOverflow.Ellipsis) }
                else Row(verticalAlignment = Alignment.CenterVertically) { Thumbnail(note, model, Modifier.size(112.dp)); Text(note.title, Modifier.padding(12.dp), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium), maxLines = 2, overflow = TextOverflow.Ellipsis) }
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

private val folderShape = GenericShape { size, _ ->
    val w = size.width; val h = size.height; val r = w * 0.04f
    moveTo(r, h * 0.06f); lineTo(w * 0.35f, h * 0.06f)
    quadraticTo(w * 0.39f, h * 0.06f, w * 0.43f, h * 0.15f)
    lineTo(w - r, h * 0.15f); quadraticTo(w, h * 0.15f, w, h * 0.15f + r)
    lineTo(w, h - r); quadraticTo(w, h, w - r, h)
    lineTo(r, h); quadraticTo(0f, h, 0f, h - r)
    lineTo(0f, h * 0.06f + r); quadraticTo(0f, h * 0.06f, r, h * 0.06f); close()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderTile(entry: NoteFolder, grid: Boolean, working: Boolean, drop: Boolean, modifier: Modifier,
    onOpen: () -> Unit, onRename: () -> Unit, onColor: () -> Unit, onDelete: () -> Unit, canDelete: Boolean) {
    var menu by remember { mutableStateOf(false) }
    val color = Color(entry.color)
    val text = if (((entry.color ushr 16) and 255) * 299 + ((entry.color ushr 8) and 255) * 587 + (entry.color and 255) * 114 > 150000) Color(0xFF202B33) else Color.White
    Surface(
        modifier = modifier.fillMaxWidth().combinedClickable(
            enabled = !working,
            onClick = onOpen,
            onLongClickLabel = AppMessages.text(R.string.folder_actions),
            onLongClick = { menu = true },
        ).semantics { contentDescription = AppMessages.text(R.string.folder_description, entry.name) }.then(if (grid) Modifier.aspectRatio(1.15f) else Modifier),
        shape = if (grid) folderShape else RoundedCornerShape(16.dp),
        color = if (grid) color else MaterialTheme.colorScheme.surfaceContainerLowest,
        contentColor = if (grid) text else MaterialTheme.colorScheme.onSurface,
        border = when {
            drop -> BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary)
            !grid -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
            else -> null
        },
        shadowElevation = if (grid) 2.dp else 0.dp,
    ) {
        @Composable fun Menu() {
            Box {
                DropdownMenu(menu && !working, { menu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    DropdownMenuItem({ Text(AppMessages.text(R.string.rename)) }, { menu = false; onRename() })
                    DropdownMenuItem({ Text(AppMessages.text(R.string.change_color)) }, { menu = false; onColor() })
                    DropdownMenuItem(
                        { Text(AppMessages.text(R.string.delete), color = if (canDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)) },
                        { menu = false; onDelete() },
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
            if (drop) Text(AppMessages.text(R.string.move_here), Modifier.align(Alignment.Center), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
        } else Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(Modifier.size(42.dp), shape = RoundedCornerShape(12.dp), color = color.copy(alpha = 0.16f)) {
                Box(contentAlignment = Alignment.Center) { Icon(ToolbarIcons.Folder, null, Modifier.size(24.dp), tint = color) }
            }
            Text(entry.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis); Menu()
        }
    }
}

@Composable
private fun NoteTile(note: NoteSummary, grid: Boolean, working: Boolean, model: EditorViewModel, modifier: Modifier,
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
        @Composable fun Details(modifier: Modifier) {
            Column(modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        note.title,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box {
                        // Keep the held pointer in the grid so it can continue into a drag.
                        DropdownMenu(menu && !working, onDismissMenu, properties = PopupProperties(focusable = false), shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            DropdownMenuItem({ Text(AppMessages.text(R.string.rename)) }, { onDismissMenu(); onRename() }, enabled = note.problem == null)
                            DropdownMenuItem({ Text(AppMessages.text(R.string.export)) }, { onDismissMenu(); onExport() }, enabled = note.problem == null)
                            DropdownMenuItem({ Text(AppMessages.text(R.string.delete), color = MaterialTheme.colorScheme.error) }, { onDismissMenu(); onDelete() })
                        }
                    }
                }
                if (note.provisional) Text(AppMessages.text(R.string.note_provisional), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(2.dp))
                Timestamp(note.createdAt, ToolbarIcons.Created, AppMessages.text(R.string.created_time))
                Timestamp(note.updatedAt, ToolbarIcons.Updated, AppMessages.text(R.string.updated_time))
                note.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }
        if (grid) Column {
            Thumbnail(note, model, Modifier.fillMaxWidth().aspectRatio(1f))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Details(Modifier.fillMaxWidth())
        } else Row(Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Thumbnail(note, model, Modifier.size(112.dp))
            VerticalDivider(Modifier.fillMaxHeight(), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Details(Modifier.weight(1f))
        }
    }
}

@Composable
private fun Timestamp(time: Long, icon: ImageVector, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = label }) {
        Icon(icon, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f))
        Text(
            noteDate.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
