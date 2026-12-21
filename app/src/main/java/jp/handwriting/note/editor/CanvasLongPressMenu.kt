package jp.handwriting.note.editor

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import kotlin.math.roundToInt

data class CanvasMenuRequest(
    val screenX: Float,
    val screenY: Float,
    val worldX: Float,
    val worldY: Float,
)

internal data class CanvasMenuPlacement(
    val offset: IntOffset,
    val placedAbove: Boolean,
)

internal fun calculateCanvasMenuPlacement(
    anchorX: Float,
    anchorY: Float,
    menuSize: IntSize,
    areaSize: IntSize,
    gapPx: Float,
    marginPx: Float,
    topSafePx: Float = marginPx,
): CanvasMenuPlacement {
    val maxX = (areaSize.width - menuSize.width - marginPx).coerceAtLeast(marginPx)
    val x = (anchorX - menuSize.width / 2f).coerceIn(marginPx, maxX)

    val aboveY = anchorY - menuSize.height - gapPx
    val belowY = anchorY + gapPx
    val maxY = (areaSize.height - menuSize.height - marginPx).coerceAtLeast(marginPx)
    val fitsAbove = aboveY >= topSafePx
    val fitsBelow = belowY <= maxY
    val placedAbove = fitsAbove || !fitsBelow
    val rawY = if (placedAbove) aboveY else belowY
    val y = rawY.coerceIn(marginPx, maxY)
    return CanvasMenuPlacement(IntOffset(x.roundToInt(), y.roundToInt()), placedAbove)
}

private val MenuExitEasing = CubicBezierEasing(0.4f, 0f, 1f, 1f)

@Composable
internal fun CanvasLongPressMenu(
    request: CanvasMenuRequest?,
    canPaste: Boolean,
    pasteEnabled: Boolean,
    onInsertSpace: (Float) -> Unit,
    onPaste: (Float, Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var displayed by remember { mutableStateOf<CanvasMenuRequest?>(null) }
    val progress = remember { Animatable(0f) }

    LaunchedEffect(request) {
        if (request != null) {
            displayed = request
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.68f, stiffness = 420f),
            )
        } else if (displayed != null) {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(120, easing = MenuExitEasing),
            )
            displayed = null
        }
    }

    val current = displayed ?: return
    val p = progress.value
    val clamped = p.coerceIn(0f, 1f)
    val interactive = request != null

    val density = LocalDensity.current
    val gapPx = with(density) { 20.dp.toPx() }
    val marginPx = with(density) { 12.dp.toPx() }
    val topSafePx = with(density) { 64.dp.toPx() }
    val slidePx = with(density) { 14.dp.toPx() }

    val accent = MaterialTheme.colorScheme.primary
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
    val textColor = MaterialTheme.colorScheme.onSurface

    Box(Modifier.fillMaxSize()) {
        // Subtle horizontal anchor line and touch point marker showing where space/paste applies.
        Canvas(Modifier.fillMaxSize()) {
            if (clamped <= 0.001f) return@Canvas
            val y = current.screenY.coerceIn(0f, size.height)
            val x = current.screenX.coerceIn(0f, size.width)
            val halfSpan = (size.width * 0.48f) * clamped
            val left = (x - halfSpan).coerceAtLeast(0f)
            val right = (x + halfSpan).coerceAtMost(size.width)
            if (right - left > 1f) {
                val lineBrush = Brush.horizontalGradient(
                    0f to Color.Transparent,
                    0.22f to accent.copy(alpha = 0.36f * clamped),
                    0.5f to accent.copy(alpha = 0.55f * clamped),
                    0.78f to accent.copy(alpha = 0.36f * clamped),
                    1f to Color.Transparent,
                    startX = left,
                    endX = right,
                )
                drawLine(
                    brush = lineBrush,
                    start = Offset(left, y),
                    end = Offset(right, y),
                    strokeWidth = 1.5.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()), 0f),
                )
            }
            val haloRadius = (9.dp.toPx()) * (0.55f + 0.45f * p.coerceAtLeast(0f))
            drawCircle(
                color = accent.copy(alpha = 0.18f * clamped),
                radius = haloRadius,
                center = Offset(x, y),
            )
            drawCircle(
                color = accent.copy(alpha = 0.92f * clamped),
                radius = 3.5.dp.toPx() * (0.5f + 0.5f * clamped),
                center = Offset(x, y),
            )
        }

        Layout(
            content = {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = surfaceColor,
                    contentColor = textColor,
                    border = BorderStroke(1.dp, borderColor),
                    shadowElevation = 8.dp,
                    tonalElevation = 3.dp,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CanvasMenuActionItem(
                            icon = ToolbarIcons.InsertSpace,
                            label = AppMessages.text(R.string.insert_space),
                            accent = accent,
                            textColor = textColor,
                            enabled = interactive,
                            leadingPadding = 16.dp,
                            trailingPadding = if (canPaste) 14.dp else 18.dp,
                            onClick = {
                                val worldY = current.worldY
                                onDismiss()
                                onInsertSpace(worldY)
                            },
                        )
                        if (canPaste) {
                            VerticalDivider(
                                modifier = Modifier.height(22.dp),
                                color = borderColor,
                            )
                            CanvasMenuActionItem(
                                icon = ToolbarIcons.Paste,
                                label = AppMessages.text(R.string.paste),
                                accent = accent,
                                textColor = textColor,
                                enabled = interactive && pasteEnabled,
                                leadingPadding = 14.dp,
                                trailingPadding = 18.dp,
                                onClick = {
                                    val worldX = current.worldX
                                    val worldY = current.worldY
                                    onDismiss()
                                    onPaste(worldX, worldY)
                                },
                            )
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        ) { measurables, constraints ->
            val area = IntSize(constraints.maxWidth, constraints.maxHeight)
            val placeable = measurables[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
            val placement = calculateCanvasMenuPlacement(
                anchorX = current.screenX,
                anchorY = current.screenY,
                menuSize = IntSize(placeable.width, placeable.height),
                areaSize = area,
                gapPx = gapPx,
                marginPx = marginPx,
                topSafePx = topSafePx,
            )
            layout(constraints.maxWidth, constraints.maxHeight) {
                val pivotX = if (placeable.width > 0) {
                    ((current.screenX - placement.offset.x) / placeable.width.toFloat()).coerceIn(0.15f, 0.85f)
                } else 0.5f
                val pivotY = if (placement.placedAbove) 1f else 0f
                val shiftY = (if (placement.placedAbove) slidePx else -slidePx) * (1f - p)
                placeable.placeWithLayer(placement.offset) {
                    alpha = clamped
                    val scale = 0.80f + 0.20f * p
                    scaleX = scale
                    scaleY = scale
                    translationY = shiftY
                    transformOrigin = TransformOrigin(pivotX, pivotY)
                }
            }
        }
    }
}

@Composable
private fun CanvasMenuActionItem(
    icon: ImageVector,
    label: String,
    accent: Color,
    textColor: Color,
    enabled: Boolean,
    leadingPadding: androidx.compose.ui.unit.Dp,
    trailingPadding: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
) {
    val contentAlpha = if (enabled) 1f else 0.38f
    Row(
        modifier = Modifier
            .clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = 44.dp)
            .padding(start = leadingPadding, end = trailingPadding, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = accent.copy(alpha = contentAlpha),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = textColor.copy(alpha = contentAlpha),
        )
    }
}
