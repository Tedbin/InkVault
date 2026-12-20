package com.inkvault.feature.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class Phase3LibraryTest {

    @Test
    fun `short landscape viewport switches bottom nav to navigation rail`() {
        assertTrue(shouldUseNavigationRailForShortHeight(screenWidthDp = 792, screenHeightDp = 360))
        assertFalse(shouldUseNavigationRailForShortHeight(screenWidthDp = 360, screenHeightDp = 792))
        assertFalse(shouldUseNavigationRailForShortHeight(screenWidthDp = 800, screenHeightDp = 600))
    }

    @Test
    fun `buildDailySeries fills contiguous dates with zero for inactive days`() {
        val today = LocalDate.of(2026, 12, 20)
        val byDay = mapOf(
            today to 15,
            today.minusDays(2) to 8,
        )
        val series = buildDailySeries(byDay, today, 7)
        assertEquals(7, series.size)
        assertEquals(today.minusDays(6), series.first().first)
        assertEquals(today, series.last().first)
        assertEquals(15, series.last().second)
        assertEquals(0, series[5].second)
        assertEquals(8, series[4].second)
    }

    @Test
    fun `recency grouping buckets items into today this week and earlier`() {
        val dayMs = 86_400_000L
        val startOfToday = 100L * dayMs
        val items = listOf(
            sampleBook("today", startOfToday + 1_000L),
            sampleBook("week", startOfToday - 2 * dayMs),
            sampleBook("earlier", startOfToday - 10 * dayMs),
        )
        val groups = items.groupByRecency(startOfTodayMs = startOfToday)
        assertEquals(3, groups.size)
        assertEquals(RecencyBucket.TODAY, groups[0].bucket)
        assertEquals(RecencyBucket.THIS_WEEK, groups[1].bucket)
        assertEquals(RecencyBucket.EARLIER, groups[2].bucket)
    }

    private fun sampleBook(id: String, lastReadMs: Long): LibraryBookUi = LibraryBookUi(
        path = "/$id.cbz",
        displayName = id,
        originalFilename = "$id.cbz",
        series = null,
        sizeBytes = 1024L,
        lastModified = lastReadMs,
        addedAt = lastReadMs,
        pageCount = 20,
        currentPage = 5,
        isFavorite = false,
        format = "cbz",
        lastReadAt = lastReadMs,
    )
}
