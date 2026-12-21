package jp.handwriting.note

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.handwriting.note.editor.EditorViewModel

@Composable
internal fun StorageSettings(model: EditorViewModel) {
    val context = LocalContext.current
    val location by model.storageLocation.collectAsStateWithLifecycle()
    val workspace by model.workspace.collectAsStateWithLifecycle()
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                model.changeStorage(uri)
            }.onFailure { error = AppMessages.text(R.string.storage_select_failed, it.localizedMessage) }
        }
    }
    Text(AppMessages.text(R.string.storage_location), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium))
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Text(
            location.label,
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(enabled = !workspace.working, onClick = { error = null; picker.launch(null) }) {
            Text(AppMessages.text(R.string.choose_folder))
        }
        if (location.custom) OutlinedButton(enabled = !workspace.working, onClick = { error = null; model.changeStorage(null) }) {
            Text(AppMessages.text(R.string.restore_default))
        }
    }
    Text(AppMessages.text(R.string.storage_help), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (location.format3) {
        Text(AppMessages.text(R.string.storage_format3_enabled), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        if (location.settingsVersions.isNotEmpty()) Text(AppMessages.text(R.string.storage_settings_conflict), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        location.settingsVersions.forEachIndexed { index, version ->
            Text(AppMessages.text(R.string.storage_settings_version_summary, version.folders, version.locations), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(enabled = !workspace.working && workspace.current == null, onClick = { model.resolveStorageSettings(version.id) }) {
                Text(if (version.local) AppMessages.text(R.string.storage_use_local_settings) else AppMessages.text(R.string.storage_use_other_settings, index + 1))
            }
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
}
