package net.neomenia.misqnotes.drawing

import androidx.ink.geometry.*
import androidx.ink.geometry.Intersection.intersects
import java.lang.ref.WeakReference
import kotlin.math.abs

object CircularEraser {
    private const val MIN_CACHED_VERTICES = 512
    private const val MAX_CACHED_VERTICES = 65_536
    private const val MAX_CACHED_MESHES = 4
    private const val MAX_OUTLINES = 64
    private const val EDGES_PER_BLOCK = 32
    private const val MAX_DIAGONAL_COORDINATE = 1e18f
    private const val SQRT_TWO = 1.4142135623730951
    private val diagonalAxes = ImmutableAffineTransform(1f, 1f, 0f, -1f, 1f, 0f)
    private data class Outline(val group: Int, val index: Int, val count: Int)
    private data class CachedOutline(val coordinates: FloatArray, val blocks: FloatArray)
    private data class CachedMesh(
        val mesh: WeakReference<PartitionedMesh>, val outlines: List<CachedOutline>, val vertices: Int,
    )
    private val outlineCache = mutableListOf<CachedMesh>()

    fun hits(mesh: PartitionedMesh, x0: Float, y0: Float, x1: Float, y1: Float, radius: Float): Boolean {
        if (ImmutableVec(x0, y0).intersects(mesh, AffineTransform.IDENTITY) ||
            ImmutableSegment(ImmutableVec(x0, y0), ImmutableVec(x1, y1)).intersects(mesh, AffineTransform.IDENTITY)) return true
        // Ink can reject an empty part of its mesh without crossing JNI for each outline vertex.
        // The box encloses the capsule, so intersections near its corners still need the exact test.
        val extent = abs(radius)
        val left = Math.nextDown(minOf(x0, x1) - extent)
        val top = Math.nextDown(minOf(y0, y1) - extent)
        val right = Math.nextUp(maxOf(x0, x1) + extent)
        val bottom = Math.nextUp(maxOf(y0, y1) + extent)
        val bounded = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()
        if (bounded &&
            !ImmutableBox.fromTwoPoints(ImmutableVec(left, top), ImmutableVec(right, bottom))
                .intersects(mesh, AffineTransform.IDENTITY)) return false
        val radiusSquared = radius * radius
        val outlines = findCachedOutlines(mesh) ?: run {
            if (bounded && missesDiagonalBounds(mesh, x0, y0, x1, y1, extent)) return false
            prepareOutlines(mesh)
        }
        if (outlines != null) {
            for ((coordinates, blocks) in outlines) {
                for (box in blocks.indices step 4) {
                    if (bounded && (blocks[box] > right || blocks[box + 1] > bottom ||
                            blocks[box + 2] < left || blocks[box + 3] < top)) continue
                    val start = box / 4 * EDGES_PER_BLOCK * 2
                    val end = minOf(start + EDGES_PER_BLOCK * 2, coordinates.size)
                    var previous = if (start == 0) coordinates.size - 2 else start - 2
                    for (current in start until end step 2) {
                        if (SweepGeometry.segmentDistanceSquared(x0, y0, x1, y1, coordinates[previous], coordinates[previous + 1],
                                coordinates[current], coordinates[current + 1]) <= radiusSquared) return true
                        previous = current
                    }
                }
            }
            return false
        }
        val point = MutableVec()
        for (group in 0 until mesh.getRenderGroupCount()) for (outline in 0 until mesh.getOutlineCount(group)) {
            val count = mesh.getOutlineVertexCount(group, outline)
            if (count == 0) continue
            mesh.populateOutlinePosition(group, outline, 0, point)
            val firstX = point.x; val firstY = point.y
            var previousX = firstX; var previousY = firstY
            for (i in 1..count) {
                if (i == count) { point.x = firstX; point.y = firstY }
                else mesh.populateOutlinePosition(group, outline, i, point)
                if (SweepGeometry.segmentDistanceSquared(x0, y0, x1, y1, previousX, previousY, point.x, point.y) <= radiusSquared) return true
                previousX = point.x; previousY = point.y
            }
        }
        return false
    }

    private fun missesDiagonalBounds(mesh: PartitionedMesh, x0: Float, y0: Float, x1: Float, y1: Float, radius: Float): Boolean {
        val bounds = mesh.computeBoundingBox() ?: return false
        val scale = maxOf(1f, abs(x0), abs(y0), abs(x1), abs(y1), radius,
            abs(bounds.xMin), abs(bounds.yMin), abs(bounds.xMax), abs(bounds.yMax))
        if (!scale.isFinite() || scale > MAX_DIAGONAL_COORDINATE) return false
        // The integer transform projects onto (x+y, y-x), so a circle projects to
        // radius * sqrt(2) on each axis. Allow for float rounding inside Ink's transform.
        val rounding = 32.0 * Math.ulp(scale)
        if (radius <= rounding) return false
        val extent = radius * SQRT_TWO + rounding
        val u0 = x0.toDouble() + y0; val u1 = x1.toDouble() + y1
        val v0 = y0.toDouble() - x0; val v1 = y1.toDouble() - x1
        val minimum = ImmutableVec(Math.nextDown((minOf(u0, u1) - extent).toFloat()),
            Math.nextDown((minOf(v0, v1) - extent).toFloat()))
        val maximum = ImmutableVec(Math.nextUp((maxOf(u0, u1) + extent).toFloat()),
            Math.nextUp((maxOf(v0, v1) + extent).toFloat()))
        return !ImmutableBox.fromTwoPoints(minimum, maximum).intersects(mesh, diagonalAxes)
    }

    private fun findCachedOutlines(mesh: PartitionedMesh): List<CachedOutline>? = synchronized(outlineCache) {
        val index = outlineCache.indexOfFirst { it.mesh.get() === mesh }
        if (index < 0) null else outlineCache.removeAt(index).also { outlineCache.add(it) }.outlines
    }

    private fun prepareOutlines(mesh: PartitionedMesh): List<CachedOutline>? {
        val outlines = mutableListOf<Outline>()
        var vertices = 0
        for (group in 0 until mesh.getRenderGroupCount()) for (index in 0 until mesh.getOutlineCount(group)) {
            val count = mesh.getOutlineVertexCount(group, index)
            if (count == 0) continue
            if (count > MAX_CACHED_VERTICES - vertices || outlines.size == MAX_OUTLINES) return null
            vertices += count
            outlines.add(Outline(group, index, count))
        }
        if (vertices < MIN_CACHED_VERTICES) return null
        val point = MutableVec()
        val prepared = outlines.map { outline ->
            val coordinates = FloatArray(outline.count * 2)
            repeat(outline.count) { vertex ->
                mesh.populateOutlinePosition(outline.group, outline.index, vertex, point)
                coordinates[vertex * 2] = point.x
                coordinates[vertex * 2 + 1] = point.y
            }
            CachedOutline(coordinates, blockBounds(coordinates))
        }
        synchronized(outlineCache) {
            outlineCache.removeAll { cached -> cached.mesh.get().let { it == null || it === mesh } }
            outlineCache.add(CachedMesh(WeakReference(mesh), prepared, vertices))
            while (outlineCache.size > MAX_CACHED_MESHES || outlineCache.sumOf { it.vertices } > MAX_CACHED_VERTICES) {
                outlineCache.removeAt(0)
            }
        }
        return prepared
    }

    private fun blockBounds(coordinates: FloatArray): FloatArray {
        val count = (coordinates.size / 2 - 1) / EDGES_PER_BLOCK + 1
        val boxes = FloatArray(count * 4)
        for (block in 0 until count) {
            val start = block * EDGES_PER_BLOCK * 2
            val end = minOf(start + EDGES_PER_BLOCK * 2, coordinates.size)
            val first = if (start == 0) coordinates.size - 2 else start - 2
            var left = coordinates[first]; var right = left
            var top = coordinates[first + 1]; var bottom = top
            for (vertex in start until end step 2) {
                val x = coordinates[vertex]; val y = coordinates[vertex + 1]
                left = minOf(left, x); right = maxOf(right, x)
                top = minOf(top, y); bottom = maxOf(bottom, y)
            }
            val offset = block * 4
            boxes[offset] = left; boxes[offset + 1] = top
            boxes[offset + 2] = right; boxes[offset + 3] = bottom
        }
        return boxes
    }
}
