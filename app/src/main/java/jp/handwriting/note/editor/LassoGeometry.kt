package jp.handwriting.note.editor

import net.neomenia.misqnotes.drawing.WorldPoint
import kotlin.math.abs

internal enum class LassoMode { FREE, RECTANGLE }

internal fun rectangleLasso(start: WorldPoint, end: WorldPoint): List<WorldPoint> = listOf(
    start, WorldPoint(end.x, start.y), end, WorldPoint(start.x, end.y),
)

/** Closed lasso against stroke center lines, including boundary and crossing segments. */
internal class LassoGeometry(val points: List<WorldPoint>) {
    private data class Bounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun overlaps(other: Bounds): Boolean = left <= other.right && right >= other.left &&
            top <= other.bottom && bottom >= other.top
    }
    private data class Edge(val from: WorldPoint, val to: WorldPoint) {
        val bounds = bounds(from, to, TOLERANCE)
    }
    private class EdgeGroup(val bounds: Bounds, val start: Int, val end: Int,
        val lower: EdgeGroup? = null, val upper: EdgeGroup? = null)

    val valid = points.size >= 3 && points.all { it.x.isFinite() && it.y.isFinite() } &&
        points.indices.any { i -> abs(cross(points[0], points[i], points[(i + 1) % points.size])) > TOLERANCE }
    private val edges = if (valid) points.indices.map { i -> Edge(points[(i + points.lastIndex) % points.size], points[i]) }
        .sortedBy { it.bounds.top } else emptyList()
    private val groups = if (edges.isNotEmpty()) group(0, edges.size) else null

    private fun group(start: Int, end: Int): EdgeGroup {
        if (end - start <= 12) {
            var area = edges[start].bounds
            for (i in start + 1 until end) area = union(area, edges[i].bounds)
            return EdgeGroup(area, start, end)
        }
        val middle = (start + end) / 2
        val lower = group(start, middle)
        val upper = group(middle, end)
        return EdgeGroup(union(lower.bounds, upper.bounds), start, end, lower, upper)
    }

    private fun anyEdge(group: EdgeGroup, area: Bounds, matches: (Edge) -> Boolean): Boolean {
        if (!group.bounds.overlaps(area)) return false
        val lower = group.lower
        if (lower != null) return anyEdge(lower, area, matches) || anyEdge(checkNotNull(group.upper), area, matches)
        for (i in group.start until group.end) {
            val edge = edges[i]
            if (edge.bounds.overlaps(area) && matches(edge)) return true
        }
        return false
    }

    fun contains(p: WorldPoint): Boolean {
        val root = groups ?: return false
        if (!p.x.isFinite() || !p.y.isFinite()) return false
        var inside = false
        val ray = Bounds(p.x, p.y, Float.POSITIVE_INFINITY, p.y)
        val boundary = anyEdge(root, ray) { edge ->
            val previous = edge.from
            val current = edge.to
            if (onSegment(previous, current, p)) return@anyEdge true
            if ((current.y > p.y) != (previous.y > p.y) &&
                p.x < (previous.x - current.x) * (p.y - current.y) / (previous.y - current.y) + current.x) inside = !inside
            false
        }
        return boundary || inside
    }
    fun intersects(a: WorldPoint, b: WorldPoint): Boolean {
        val root = groups ?: return false
        if (contains(a) || contains(b)) return true
        return anyEdge(root, bounds(a, b, TOLERANCE)) { edge -> segments(a, b, edge.from, edge.to) }
    }
    private fun segments(a: WorldPoint, b: WorldPoint, c: WorldPoint, d: WorldPoint): Boolean {
        val abC = cross(a, b, c); val abD = cross(a, b, d)
        val cdA = cross(c, d, a); val cdB = cross(c, d, b)
        return (abC > 0 && abD < 0 || abC < 0 && abD > 0) && (cdA > 0 && cdB < 0 || cdA < 0 && cdB > 0) ||
            onSegment(a, b, c) || onSegment(a, b, d) || onSegment(c, d, a) || onSegment(c, d, b)
    }
    private fun onSegment(a: WorldPoint, b: WorldPoint, p: WorldPoint): Boolean =
        abs(cross(a, b, p)) < TOLERANCE && p.x >= minOf(a.x, b.x) - TOLERANCE && p.x <= maxOf(a.x, b.x) + TOLERANCE &&
            p.y >= minOf(a.y, b.y) - TOLERANCE && p.y <= maxOf(a.y, b.y) + TOLERANCE
    private fun cross(a: WorldPoint, b: WorldPoint, c: WorldPoint) = (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)

    private companion object {
        const val TOLERANCE = .001f

        fun bounds(a: WorldPoint, b: WorldPoint, padding: Float) = Bounds(
            minOf(a.x, b.x) - padding, minOf(a.y, b.y) - padding,
            maxOf(a.x, b.x) + padding, maxOf(a.y, b.y) + padding,
        )
        fun union(a: Bounds, b: Bounds) = Bounds(
            minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom),
        )
    }
}
