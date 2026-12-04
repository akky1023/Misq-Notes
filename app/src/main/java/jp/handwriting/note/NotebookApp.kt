package jp.handwriting.note

import jp.handwriting.note.AppMessages
import jp.handwriting.note.R

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.handwriting.note.editor.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
fun NotebookApp(model: EditorViewModel, onCanvas: (InkCanvasView) -> Unit, onCanvasDisposed: (InkCanvasView) -> Unit, onNotes: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { model.refreshConflicts(); delay(10_000) }
        }
    }
    val state by model.workspace.collectAsStateWithLifecycle()
    val library by model.library.collectAsStateWithLifecycle()
    val openingPreview by model.openingNotePreview.collectAsStateWithLifecycle()
    val preview = openingPreview.takeIf { state.working && state.current == null }
    var openingInkDrawn by remember(preview) { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    NotebookTheme(library.value.theme, library.value.amoled) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box {
                if (!state.initializing) {
                    if (state.current == null) {
                        if (settings) GeneralSettingsScreen(model) { settings = false }
                        else NoteList(state.notes, state.working, model, folder, { folder = it }, onSettings = { settings = true })
                    } else key(state.current!!.id) { EditorScreen(model, onCanvas, onCanvasDisposed, onNotes) }
                }
                if (preview != null) {
                    Canvas(Modifier.fillMaxSize().safeDrawingPadding().clipToBounds()) {
                        openingInkDrawn = preview.draw(drawContext.canvas.nativeCanvas, size.width.roundToInt(), size.height.roundToInt())
                    }
                }
                // Overlay notices so an IO error cannot resize the canvas midway through a stroke.
                    if (state.error != null || state.syncError != null || state.recovered) {
                        val error = state.error ?: state.syncError
                        Surface(Modifier.align(Alignment.TopCenter).statusBarsPadding(), color = if (error != null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer) {
                            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(error ?: AppMessages.text(R.string.recovered_notice), Modifier.weight(1f))
                                if (state.current != null) {
                                    if (error != null) ToolAction(AppMessages.text(R.string.retry), ToolbarIcons.Redo, onClick = model::retry)
                                    if (!state.saveFailed && state.syncError == null) ToolAction(AppMessages.text(R.string.close), ToolbarIcons.Close, onClick = model::clearError)
                                } else {
                                    if (error != null) TextButton(onClick = model::retry) { Text(AppMessages.text(R.string.retry)) }
                                    if (!state.saveFailed && state.syncError == null) TextButton(onClick = model::clearError) { Text(AppMessages.text(R.string.close)) }
                                }
                            }
                        }
                    }
                if (state.working) {
                    val scrim = if (openingInkDrawn) Modifier
                        else Modifier.background(MaterialTheme.colorScheme.background.copy(alpha = 0.6f))
                    Box(Modifier.fillMaxSize().then(scrim).pointerInput(Unit) {
                        awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                    }, contentAlignment = Alignment.Center) {
                        if (!openingInkDrawn) {
                            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                CircularProgressIndicator()
                                Text(AppMessages.text(state.workingMessage), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                if (!state.initializing) MergeReviewDialog(model)
            }
        }
    }
}

