package jp.handwriting.note

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.handwriting.note.editor.*
import jp.handwriting.note.storage.AppThemeMode
import jp.handwriting.note.storage.GRID_COLUMNS_RANGE

@Composable
internal fun GeneralSettingsScreen(model: EditorViewModel, onBack: () -> Unit) {
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val workspace by model.workspace.collectAsStateWithLifecycle()
    val library by model.library.collectAsStateWithLifecycle()
    var section by rememberSaveable { mutableStateOf<String?>(null) }
    var pressure by rememberSaveable { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val back = {
        focusManager.clearFocus()
        if (section == null) onBack() else section = null
    }
    BackHandler(onBack = back)
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 20.dp, vertical = 16.dp), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().fillMaxHeight().semantics { contentDescription = AppMessages.text(R.string.settings_content) }) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                ) {
                    ToolAction(AppMessages.text(R.string.back), ToolbarIcons.Back, onClick = back)
                }
                Text(
                    when (section) {
                        "appearance" -> AppMessages.text(R.string.appearance)
                        "pen" -> AppMessages.text(R.string.pen_settings)
                        "notes" -> AppMessages.text(R.string.note_defaults)
                        "language" -> AppMessages.text(R.string.language)
                        else -> AppMessages.text(R.string.settings)
                    },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (preferences.saving || library.saving) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
            AnimatedContent(
                targetState = section,
                modifier = Modifier.fillMaxWidth().weight(1f),
                transitionSpec = {
                    val forward = initialState == null && targetState != null
                    val offset = { width: Int -> if (forward) width / 8 else -width / 8 }
                    (fadeIn(tween(170)) + slideInHorizontally(tween(170), offset)) togetherWith
                        (fadeOut(tween(120)) + slideOutHorizontally(tween(120)) { -offset(it) })
                },
                label = "settingsSection",
            ) { currentSection ->
                val scroll = rememberScrollState()
                Box(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(scroll).padding(top = 20.dp, bottom = 24.dp, end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        when (currentSection) {
                            "appearance" -> {
                                SettingsCard {
                                    var menu by remember { mutableStateOf(false) }
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(AppMessages.text(R.string.theme), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                        Box {
                                            SettingsDropdownChip(
                                                text = library.value.theme.label,
                                                description = AppMessages.text(R.string.choose_theme),
                                                onClick = { menu = true },
                                            )
                                            DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                                AppThemeMode.entries.forEach { mode ->
                                                    DropdownMenuItem(
                                                        text = { Text(mode.label) },
                                                        onClick = { menu = false; model.theme(mode) },
                                                        trailingIcon = { if (library.value.theme == mode) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (library.value.theme != AppThemeMode.LIGHT) {
                                        SettingsDivider()
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .toggleable(library.value.amoled, role = Role.Switch, onValueChange = model::amoled)
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text("AMOLED", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                            Switch(library.value.amoled, onCheckedChange = null)
                                        }
                                    }
                                }
                                Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(
                                        AppMessages.text(R.string.grid_max_columns),
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    )
                                    SettingsCard {
                                        GridColumnsSettingRow(
                                            label = AppMessages.text(R.string.grid_max_columns_portrait),
                                            current = library.value.gridColumnsPortrait,
                                            onSelect = model::gridColumnsPortrait,
                                        )
                                        SettingsDivider()
                                        GridColumnsSettingRow(
                                            label = AppMessages.text(R.string.grid_max_columns_landscape),
                                            current = library.value.gridColumnsLandscape,
                                            onSelect = model::gridColumnsLandscape,
                                        )
                                        Text(
                                            AppMessages.text(R.string.grid_max_columns_help),
                                            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            "pen" -> {
                                SettingsCard {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Text(AppMessages.text(R.string.suppress_gestures), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                            Switch(library.value.suppressPenGestures, model::suppressPenGestures)
                                        }
                                        Text(
                                            AppMessages.text(R.string.suppress_gestures_help),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    SettingsDivider()
                                    Row(
                                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { pressure = true }
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(AppMessages.text(R.string.pressure_strength), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                        Icon(ToolbarIcons.ChevronRight, AppMessages.text(R.string.open_pressure_strength), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                SettingsCard {
                                    PenButton.entries.forEachIndexed { index, button ->
                                        if (index > 0) SettingsDivider()
                                        var menu by remember { mutableStateOf(false) }
                                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(button.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                            Box {
                                                SettingsDropdownChip(
                                                    text = preferences.value.buttonActions[button.ordinal].label,
                                                    enabled = !workspace.working,
                                                    onClick = { menu = true },
                                                )
                                                DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                                    PenButtonAction.entries.forEach { action ->
                                                        DropdownMenuItem(
                                                            text = { Text(action.label) },
                                                            onClick = { menu = false; model.buttonAction(button, action) },
                                                            trailingIcon = { if (preferences.value.buttonActions[button.ordinal] == action) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            "notes" -> {
                                SettingsCard {
                                    var previewMenu by remember { mutableStateOf(false) }
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(AppMessages.text(R.string.preview_position), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                        Box {
                                            SettingsDropdownChip(
                                                text = AppMessages.text(if (library.value.previewOnRight) R.string.position_right else R.string.position_left),
                                                description = AppMessages.text(R.string.preview_position),
                                                onClick = { previewMenu = true },
                                            )
                                            DropdownMenu(previewMenu, { previewMenu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                                listOf(false to R.string.position_left, true to R.string.position_right).forEach { (right, label) ->
                                                    DropdownMenuItem(
                                                        text = { Text(AppMessages.text(label)) },
                                                        onClick = { previewMenu = false; model.previewOnRight(right) },
                                                        trailingIcon = { if (library.value.previewOnRight == right) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    SettingsDivider()
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .toggleable(preferences.value.pinchResizeMedia, role = Role.Switch, onValueChange = model::pinchResizeMedia)
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(AppMessages.text(R.string.pinch_resize_media), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                        Switch(preferences.value.pinchResizeMedia, onCheckedChange = null)
                                    }
                                    SettingsDivider()
                                    StrokeCacheSettings(library.value.strokeCache, model::strokeCache)
                                    SettingsDivider()
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(AppMessages.text(R.string.undo_redo_history_limit), style = MaterialTheme.typography.bodyLarge)
                                            Text(
                                                AppMessages.text(R.string.undo_redo_history_limit_help),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        val savedHistoryLimit = preferences.value.undoRedoHistoryLimit
                                        var historyLimitText by rememberSaveable(savedHistoryLimit) {
                                            mutableStateOf(savedHistoryLimit.toString())
                                        }
                                        val commitHistoryLimit = {
                                            val entered = historyLimitText.toIntOrNull()
                                            if (entered != null && entered >= 0) {
                                                historyLimitText = entered.toString()
                                                if (entered != savedHistoryLimit) model.undoRedoHistoryLimit(entered)
                                            } else {
                                                historyLimitText = savedHistoryLimit.toString()
                                            }
                                        }
                                        OutlinedTextField(
                                            value = historyLimitText,
                                            onValueChange = { text ->
                                                if (text.length <= 10 && text.all { it in '0'..'9' }) historyLimitText = text
                                            },
                                            modifier = Modifier.width(108.dp).semantics {
                                                contentDescription = AppMessages.text(R.string.undo_redo_history_limit)
                                            }.onFocusChanged { state -> if (!state.isFocused) commitHistoryLimit() },
                                            singleLine = true,
                                            shape = RoundedCornerShape(12.dp),
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                                            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                        )
                                    }
                                }
                                SettingsCard {
                                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        StorageSettings(model)
                                    }
                                }
                                Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(
                                        AppMessages.text(R.string.new_note_background),
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    )
                                    PaperSettings(library.value.paper, model::defaultPaper)
                                }
                            }
                            "language" -> {
                                SettingsCard {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        LanguageSettings()
                                    }
                                }
                            }
                            else -> {
                                SettingsCard {
                                    val entries = listOf(
                                        Triple("appearance", AppMessages.text(R.string.appearance), ToolbarIcons.Palette),
                                        Triple("pen", AppMessages.text(R.string.pen_settings), ToolbarIcons.Pen),
                                        Triple("notes", AppMessages.text(R.string.note_defaults), ToolbarIcons.Paper),
                                        Triple("language", AppMessages.text(R.string.language), ToolbarIcons.Language),
                                    )
                                    entries.forEachIndexed { index, (id, title, icon) ->
                                        if (index > 0) SettingsDivider()
                                        Row(
                                            Modifier.fillMaxWidth().clickable { section = id }
                                                .padding(horizontal = 16.dp, vertical = 14.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                                        ) {
                                            Surface(
                                                Modifier.size(40.dp),
                                                shape = RoundedCornerShape(12.dp),
                                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                            ) {
                                                Box(contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(20.dp)) }
                                            }
                                            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium))
                                            Icon(ToolbarIcons.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                        preferences.error?.let {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                ToolAction(AppMessages.text(R.string.retry_save), ToolbarIcons.Redo, !preferences.saving, onClick = model::retryPreferences)
                            }
                        }
                        library.error?.let {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                ToolAction(AppMessages.text(R.string.retry_save), ToolbarIcons.Redo, !library.saving, onClick = model::retryLibrary)
                            }
                        }
                    }
                    ColumnScrollIndicator(scroll, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(4.dp))
                }
            }
        }
    }
    if (pressure) {
        val windowSize = LocalWindowInfo.current.containerSize
        val side = with(LocalDensity.current) { minOf(420.dp, windowSize.width.toDp() - 64.dp, windowSize.height.toDp() - 120.dp).coerceAtLeast(120.dp) }
        Dialog(onDismissRequest = { pressure = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                shadowElevation = 8.dp,
            ) {
                Column(Modifier.width(side + 32.dp).padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(AppMessages.text(R.string.pressure_strength), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
                    PressureCurveSettings(preferences.value.pressureCurve, !workspace.working, model::pressureCurve, graphOnly = true)
                }
            }
        }
    }
}

@Composable
internal fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
    ) {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
    )
}

@Composable
internal fun SettingsDropdownChip(
    text: String,
    description: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = if (description != null) Modifier.semantics { contentDescription = description } else Modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text,
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                ToolbarIcons.Expand,
                null,
                Modifier.size(16.dp),
                tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            )
        }
    }
}

@Composable
private fun GridColumnsSettingRow(label: String, current: Int, onSelect: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Box {
            SettingsDropdownChip(
                text = AppMessages.text(R.string.grid_columns_count, current),
                description = label,
                onClick = { menu = true },
            )
            DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                GRID_COLUMNS_RANGE.forEach { count ->
                    DropdownMenuItem(
                        text = { Text(AppMessages.text(R.string.grid_columns_count, count)) },
                        onClick = { menu = false; onSelect(count) },
                        trailingIcon = { if (current == count) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                    )
                }
            }
        }
    }
}

@Composable
private fun StrokeCacheSettings(current: StrokeCacheMode, onChange: (StrokeCacheMode) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val labels = listOf(
        R.string.stroke_cache_limited, R.string.stroke_cache_visible,
        R.string.stroke_cache_nearby, R.string.stroke_cache_all,
    )
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(AppMessages.text(R.string.stroke_cache), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Box(Modifier.weight(1.4f), contentAlignment = Alignment.CenterEnd) {
                SettingsDropdownChip(
                    text = AppMessages.text(labels[current.ordinal]),
                    description = AppMessages.text(R.string.stroke_cache),
                    onClick = { menu = true },
                )
                DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    StrokeCacheMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(AppMessages.text(labels[mode.ordinal])) },
                            onClick = { menu = false; onChange(mode) },
                            trailingIcon = { if (current == mode) Icon(ToolbarIcons.Check, null, tint = MaterialTheme.colorScheme.primary) },
                        )
                    }
                }
            }
        }
        Text(
            AppMessages.text(R.string.stroke_cache_help),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
