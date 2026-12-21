package jp.handwriting.note.editor

import jp.handwriting.note.AppMessages
import jp.handwriting.note.R

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

@Composable
internal fun NoteOptionsDialog(model: EditorViewModel, id: String, title: String, onDismiss: () -> Unit, onBackground: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var success by remember { mutableStateOf(false) }
    val complete: (android.net.Uri?) -> Unit = { uri ->
        val source = pending?.let(::File)
        if (uri == null) { source?.delete(); pending = null; busy = false }
        else scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(source).inputStream().use { input ->
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { input.copyTo(it) }
                    }
                }
                success = true
            } catch (e: Exception) { error = AppMessages.text(R.string.export_failed, e.localizedMessage) }
            finally { source?.delete(); pending = null; busy = false }
        }
    }
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf"), complete)
    val png = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png"), complete)
    val notebook = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream"), complete)
    fun exportNotebook() {
        scope.launch {
            busy = true; error = null; success = false
            val file = File(context.cacheDir, "export-${UUID.randomUUID()}.tmp")
            try {
                model.exportNotebookFile(id, file)
                pending = file.path
                notebook.launch(title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(100) + ".misq")
            } catch (e: Exception) { file.delete(); busy = false; error = AppMessages.text(R.string.export_failed, e.localizedMessage) }
        }
    }
    fun export(format: NoteExportFormat) {
        scope.launch {
            busy = true; error = null; success = false
            try {
                val snapshot = model.exportSnapshot(id)
                val file = withContext(Dispatchers.IO) {
                    File(context.cacheDir, "export-${UUID.randomUUID()}.${format.extension}").also { file ->
                        try { file.outputStream().use { NoteExport.write(format, snapshot.entries.map { it.value }, snapshot.manifest.info.paper, it) } }
                        catch (e: Exception) { file.delete(); throw e }
                    }
                }
                pending = file.path
                val name = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(100) + ".${format.extension}"
                if (format == NoteExportFormat.PDF) pdf.launch(name) else png.launch(name)
            } catch (e: Exception) { busy = false; error = AppMessages.text(R.string.export_failed, e.localizedMessage) }
        }
    }
    EditorPopover(onDismiss = onDismiss, dismissEnabled = !busy, title = null, content = {
        HideDialogStatusBar()
        val close = LocalPopoverExit.current
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            onBackground?.let { open ->
                Surface(
                    onClick = { close(open) },
                    enabled = !busy,
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(ToolbarIcons.Paper, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(AppMessages.text(R.string.note_background), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
                        Icon(ToolbarIcons.ChevronRight, AppMessages.text(R.string.open_note_background), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExportFormatTile(
                    icon = ToolbarIcons.Pdf,
                    label = "PDF",
                    description = AppMessages.text(R.string.export_pdf),
                    tint = MaterialTheme.colorScheme.error,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = { export(NoteExportFormat.PDF) },
                )
                ExportFormatTile(
                    icon = ToolbarIcons.Image,
                    label = "PNG",
                    description = AppMessages.text(R.string.export_png),
                    tint = MaterialTheme.colorScheme.primary,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = { export(NoteExportFormat.PNG) },
                )
            }
            Surface(
                onClick = ::exportNotebook,
                enabled = !busy,
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(ToolbarIcons.Save, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(AppMessages.text(R.string.export_notebook_file), style = MaterialTheme.typography.labelLarge)
                }
            }
            if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            if (success) Text(AppMessages.text(R.string.export_complete), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }, actions = {
        val close = LocalPopoverExit.current
        TextButton(enabled = !busy, onClick = { close(onDismiss) }) { Text(AppMessages.text(R.string.close)) }
    })
}

@Composable
private fun ExportFormatTile(
    icon: ImageVector,
    label: String,
    description: String,
    tint: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column(
            Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, description, Modifier.size(26.dp), tint = tint)
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
