package jp.handwriting.note.editor

/** Detects a newly drawn underline under a row of existing ink. */
internal object UnderlineMarkRecognition {
    private const val MINIMUM_LENGTH = 96f
    private const val MINIMUM_ASPECT_RATIO = 7f
    private const val MAXIMUM_GAP_ABOVE_LINE = 80f
    private const val MINIMUM_TEXT_STROKES = 3
    private const val MINIMUM_HORIZONTAL_COVERAGE = 0.62f

    fun isCandidateLine(underline: StrokeIndex.Bounds): Boolean {
        val width = underline.right - underline.left
        val height = underline.bottom - underline.top
        return width >= MINIMUM_LENGTH && width >= height * MINIMUM_ASPECT_RATIO
    }

    fun searchRegion(underline: StrokeIndex.Bounds): StrokeIndex.Bounds = StrokeIndex.Bounds(
        underline.left, underline.top - MAXIMUM_GAP_ABOVE_LINE, underline.right, underline.top,
    )

    fun matches(underline: StrokeIndex.Bounds, existingInk: List<StrokeIndex.Bounds>): Boolean {
        val width = underline.right - underline.left
        val height = underline.bottom - underline.top
        if (!isCandidateLine(underline)) return false

        val textBottom = underline.top - maxOf(8f, height)
        val nearestTextBottom = underline.top - MAXIMUM_GAP_ABOVE_LINE
        val textStrokes = existingInk.filter { ink ->
            ink.bottom > nearestTextBottom && ink.bottom <= underline.top && ink.top < textBottom &&
                ink.right > underline.left && ink.left < underline.right
        }
        if (textStrokes.size < MINIMUM_TEXT_STROKES) return false

        val intervals = textStrokes.mapNotNull { ink ->
            val left = maxOf(underline.left, ink.left)
            val right = minOf(underline.right, ink.right)
            if (right > left) left to right else null
        }.sortedBy { it.first }
        if (intervals.isEmpty()) return false

        var covered = 0f
        var start = intervals.first().first
        var end = intervals.first().second
        for ((left, right) in intervals.drop(1)) {
            if (left <= end) end = maxOf(end, right)
            else {
                covered += end - start
                start = left
                end = right
            }
        }
        covered += end - start
        return covered / width >= MINIMUM_HORIZONTAL_COVERAGE
    }
}
