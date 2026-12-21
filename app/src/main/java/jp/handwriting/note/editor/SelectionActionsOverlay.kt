package jp.handwriting.note.editor

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import kotlin.math.roundToInt

@Composable
internal fun SelectionActionsOverlay(
    selection: SelectionOverlay?,
    onDelete: () -> Unit,
    onClear: () -> Unit,
    onCopy: () -> Unit = {},
    onCut: () -> Unit = {},
    onCapture: () -> Unit = {},
) {
    if (selection == null) return
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        entrance.animateTo(1f, spring(dampingRatio = 0.75f, stiffness = 480f))
    }
    var area by remember { mutableStateOf(IntSize.Zero) }
    var panel by remember { mutableStateOf(IntSize.Zero) }
    val gap = with(LocalDensity.current) { 10.dp.toPx() }
    val backButtonArea = with(LocalDensity.current) { 64.dp.toPx() }
    val p = entrance.value
    Box(Modifier.fillMaxSize().onSizeChanged { area = it }) {
        Surface(
            Modifier.offset {
                val x = (selection.right - panel.width).coerceIn(0f, (area.width - panel.width).coerceAtLeast(0).toFloat())
                val above = selection.top - panel.height - gap
                val preferredY = if (above >= gap) above else selection.bottom + gap
                val safeY = if (x < backButtonArea && preferredY < backButtonArea) maxOf(backButtonArea, selection.bottom + gap) else preferredY
                val y = safeY.coerceIn(0f, (area.height - panel.height).coerceAtLeast(0).toFloat())
                IntOffset(x.roundToInt(), y.roundToInt())
            }.onSizeChanged { panel = it }
                .graphicsLayer {
                    val measured = panel.width > 0 && panel.height > 0
                    alpha = if (measured) p.coerceIn(0f, 1f) else 0f
                    val scale = 0.88f + 0.12f * p
                    scaleX = scale
                    scaleY = scale
                }
                .pointerInput(Unit) { detectTapGestures(onTap = {}) },
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)),
            tonalElevation = 3.dp,
            shadowElevation = 8.dp,
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 36.dp) {
                Row(
                    Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    ToolAction(AppMessages.text(R.string.duplicate_selection), ToolbarIcons.Copy, selection.enabled, onClick = onCopy)
                    ToolAction(AppMessages.text(R.string.cut_selection), ToolbarIcons.Cut, selection.enabled, onClick = onCut)
                    if (selection.canCapture) ToolAction(AppMessages.text(R.string.capture_selection), ToolbarIcons.Capture, selection.enabled, onClick = onCapture)
                    VerticalDivider(Modifier.height(20.dp).padding(horizontal = 2.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                    ToolAction(AppMessages.text(R.string.delete_selection), ToolbarIcons.Delete, selection.enabled, onClick = onDelete)
                    ToolAction(AppMessages.text(R.string.clear_selection), ToolbarIcons.Close, selection.enabled, onClick = onClear)
                }
            }
        }
    }
}
