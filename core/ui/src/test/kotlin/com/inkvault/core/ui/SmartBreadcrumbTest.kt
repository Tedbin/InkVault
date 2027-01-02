package com.inkvault.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartBreadcrumbTest {

    @Test fun `fits all items without collapsing when width is sufficient`() {
        val items = listOf(
            BreadcrumbItem("NAS", "/"),
            BreadcrumbItem("Comics", "/Comics"),
            BreadcrumbItem("Action", "/Comics/Action"),
        )
        val plan = computeBreadcrumbLayout(
            items = items,
            itemWidthsPx = listOf(60, 80, 80),
            chevronWidthPx = 20,
            ellipsisWidthPx = 44,
            availablePx = 400,
            minCurrentWidthPx = 80,
        )
        assertEquals("NAS", plan.leadingRoot.label)
        assertTrue(plan.collapsed.isEmpty())
        assertEquals(listOf("Comics", "Action"), plan.trailing.map { it.label })
    }

    @Test fun `pins root and current directory and folds middle ancestors when overflowing`() {
        val items = listOf(
            BreadcrumbItem("NAS", "/"),
            BreadcrumbItem("ACG", "/ACG"),
            BreadcrumbItem("Manga", "/ACG/Manga"),
            BreadcrumbItem("Series", "/ACG/Manga/Series"),
            BreadcrumbItem("Volume 01", "/ACG/Manga/Series/Volume 01"),
        )
        val plan = computeBreadcrumbLayout(
            items = items,
            itemWidthsPx = listOf(70, 80, 90, 90, 120),
            chevronWidthPx = 20,
            ellipsisWidthPx = 44,
            availablePx = 320,
            minCurrentWidthPx = 110,
        )
        assertEquals("NAS", plan.leadingRoot.label)
        assertEquals(listOf("ACG", "Manga", "Series"), plan.collapsed.map { it.label })
        assertEquals(listOf("Volume 01"), plan.trailing.map { it.label })
    }

    @Test fun `greedily keeps immediate parent when space permits after ellipsis`() {
        val items = listOf(
            BreadcrumbItem("NAS", "/"),
            BreadcrumbItem("A", "/A"),
            BreadcrumbItem("B", "/A/B"),
            BreadcrumbItem("Parent", "/A/B/Parent"),
            BreadcrumbItem("Current", "/A/B/Parent/Current"),
        )
        val plan = computeBreadcrumbLayout(
            items = items,
            itemWidthsPx = listOf(60, 90, 90, 70, 90),
            chevronWidthPx = 20,
            ellipsisWidthPx = 44,
            availablePx = 380,
            minCurrentWidthPx = 90,
        )
        assertEquals("NAS", plan.leadingRoot.label)
        assertEquals(listOf("A", "B"), plan.collapsed.map { it.label })
        assertEquals(listOf("Parent", "Current"), plan.trailing.map { it.label })
    }
}
