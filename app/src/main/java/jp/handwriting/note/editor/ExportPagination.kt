package jp.handwriting.note.editor

import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import java.util.TreeSet

/** Bounds already include brush thickness. A break in a gap cannot sever a stroke. */
internal object ExportPagination {
    data class Band(val top: Float, val bottom: Float) {
        init { require(top.isFinite() && bottom.isFinite() && bottom >= top) }
    }
    data class Page(val top: Float, val bottom: Float)
    fun pages(bands: List<Band>, height: Float, contentBottom: Float): List<Page> {
        require(height.isFinite() && height > 0 && contentBottom.isFinite() && contentBottom > 0)
        val merged = mutableListOf<Band>()
        for (band in bands.sortedBy { it.top }) {
            val previous = merged.lastOrNull()
            if (previous != null && band.top <= previous.bottom) merged[merged.lastIndex] = Band(previous.top, maxOf(previous.bottom, band.bottom))
            else merged += band
        }
        val pages = mutableListOf<Page>()
        var top = 0f
        var bandIndex = 0
        while (top < contentBottom) {
            check(pages.size < 10000) { AppMessages.text(R.string.pdf_too_many_pages) }
            val target = minOf(top + height, contentBottom)
            while (bandIndex < merged.size && merged[bandIndex].bottom <= target) bandIndex++
            val crossing = merged.getOrNull(bandIndex)?.takeIf { it.top < target }
            // If the uninterrupted ink band is taller than a page, splitting is unavoidable.
            val bottom = if (crossing != null && crossing.top > top + 1f) crossing.top else target
            check(bottom > top) { AppMessages.text(R.string.pagination_failed) }
            pages += Page(top, bottom)
            top = bottom
        }
        return pages
    }

    /** The active indices retain the document's drawing order and are valid during the callback. */
    fun drawPages(pages: List<Page>, bands: List<Band?>, draw: (Int, Page, Iterable<Int>) -> Unit) {
        val strokes = bands.indices.filter { bands[it] != null }
        val starts = strokes.sortedBy { checkNotNull(bands[it]).top }
        val ends = strokes.sortedBy { checkNotNull(bands[it]).bottom }
        val active = TreeSet<Int>()
        var nextStart = 0
        var nextEnd = 0
        pages.forEachIndexed { index, page ->
            while (nextStart < starts.size && checkNotNull(bands[starts[nextStart]]).top <= page.bottom) {
                active.add(starts[nextStart++])
            }
            while (nextEnd < ends.size && checkNotNull(bands[ends[nextEnd]]).bottom < page.top) {
                active.remove(ends[nextEnd++])
            }
            draw(index, page, active)
        }
    }
}
