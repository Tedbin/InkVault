package com.inkvault.model

/** How many pages one screen shows (§5.2 page layouts). */
enum class PageLayout {
    SINGLE,

    /** Two pages side by side: 1-2, 3-4, … */
    DOUBLE,

    /**
     * Two pages side by side after a cover that stands alone: 1, 2-3, 4-5, … Printed comics are
     * bound this way, so the facing pages of a spread only line up when the cover is on its own.
     */
    DOUBLE_WITH_COVER,

    /** Pages stacked top to bottom and scrolled freely, fit to width: webtoons and long strips. */
    CONTINUOUS_VERTICAL,
    ;

    /**
     * The layout to actually use on a screen of this orientation. Two pages side by side on a
     * phone held upright shrink each page to under half the width — body text becomes
     * unreadable and most of the screen is letterbox — so the two-page layouts apply in
     * landscape only and a portrait screen shows one page. When [autoDualInLandscape] is enabled,
     * a [SINGLE] layout automatically upgrades to [DOUBLE_WITH_COVER] in landscape (#37).
     */
    fun forScreen(landscape: Boolean, autoDualInLandscape: Boolean = false): PageLayout = when {
        !landscape && (this == DOUBLE || this == DOUBLE_WITH_COVER) -> SINGLE
        landscape && autoDualInLandscape && this == SINGLE -> DOUBLE_WITH_COVER
        else -> this
    }
}

/**
 * Groups a book's pages into what one screen shows, in book order.
 */
object Spreads {

    fun of(pageCount: Int, layout: PageLayout, shiftOffset: Boolean = false): List<IntRange> {
        if (pageCount <= 0) return emptyList()
        if (layout == PageLayout.SINGLE || layout == PageLayout.CONTINUOUS_VERTICAL) {
            return (0 until pageCount).map { it..it }
        }
        val spreads = ArrayList<IntRange>((pageCount + 1) / 2 + 1)
        val soloCover = (layout == PageLayout.DOUBLE_WITH_COVER) != shiftOffset
        var first = 0
        if (soloCover) {
            spreads += 0..0
            first = 1
        }
        while (first < pageCount) {
            val last = minOf(first + 1, pageCount - 1)
            spreads += first..last
            first = last + 1
        }
        return spreads
    }

    /** Formats a 0-based [spread] into a human-readable page or spread range, e.g. "179–180 / 265" (#37). */
    fun formatRange(spread: IntRange, pageCount: Int): String {
        val safeTotal = pageCount.coerceAtLeast(1)
        if (spread.isEmpty()) return "1 / $safeTotal"
        val start = (spread.first + 1).coerceIn(1, safeTotal)
        val end = (spread.last + 1).coerceIn(start, safeTotal)
        return if (start == end) "$start / $safeTotal" else "$start–$end / $safeTotal"
    }

    /** The spread at [index], clamped into range; empty when there are no spreads at all. */
    fun at(spreads: List<IntRange>, index: Int): IntRange =
        if (spreads.isEmpty()) IntRange.EMPTY else spreads[index.coerceIn(0, spreads.lastIndex)]

    /** The spread showing book [page], clamped to the book: spreads are ordered and contiguous. */
    fun indexOf(spreads: List<IntRange>, page: Int): Int {
        if (spreads.isEmpty()) return 0
        var low = 0
        var high = spreads.lastIndex
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (spreads[mid].first <= page) low = mid else high = mid - 1
        }
        return low
    }
}
