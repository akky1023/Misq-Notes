package net.neomenia.misqnotes.drawing

import androidx.ink.brush.ExperimentalInkCustomBrushApi
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput

/** Rendering-only geometry: saved coordinates and pressures remain untouched. */
data class LocalStrokeGeometry(val stroke: Stroke, val x: Float, val y: Float)

object StrokeLocalCoordinates {
    @OptIn(ExperimentalInkCustomBrushApi::class)
    fun create(source: Stroke, epsilon: Float = source.brush.epsilon): LocalStrokeGeometry {
        if (source.inputs.isEmpty()) return LocalStrokeGeometry(source, 0f, 0f)
        val brush = if (epsilon < source.brush.epsilon) source.brush.copy(epsilon = epsilon) else source.brush
        val point = source.inputs.populate(0, StrokeInput())
        val originX = point.x
        val originY = point.y
        if (originX == 0f && originY == 0f) {
            return LocalStrokeGeometry(if (brush === source.brush) source else Stroke(brush, source.inputs), 0f, 0f)
        }
        val inputs = MutableStrokeInputBatch()
        for (i in 0 until source.inputs.size) {
            source.inputs.populate(i, point)
            inputs.add(point.toolType, point.x - originX, point.y - originY, point.elapsedTimeMillis,
                point.strokeUnitLengthCm, point.pressure, point.tiltRadians, point.orientationRadians)
        }
        inputs.setNoiseSeed(source.inputs.getNoiseSeed())
        return LocalStrokeGeometry(Stroke(brush, inputs), originX, originY)
    }
}
