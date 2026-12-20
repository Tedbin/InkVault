package com.inkvault.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsQaRegressionTest {

    @Test
    fun `stripLeadingTitle removes repeated ASCII and CJK title prefixes`() {
        assertEquals(
            "Follows your wallpaper colours.",
            stripLeadingTitle("Dynamic colour", "Dynamic colour. Follows your wallpaper colours."),
        )
        assertEquals(
            "跟随系统壁纸提取主题色。",
            stripLeadingTitle("动态取色", "动态取色。跟随系统壁纸提取主题色。"),
        )
        assertEquals(
            "音量减向后翻页，音量加向前翻页。",
            stripLeadingTitle("音量键翻页", "音量键翻页：音量减向后翻页，音量加向前翻页。"),
        )
        assertEquals(
            "Pure black background in dark mode.",
            stripLeadingTitle("True black", "Pure black background in dark mode."),
        )
    }

    @Test
    fun `formatCacheBytes formats zero, KB, MB and GB readably`() {
        assertEquals("0 MB", formatCacheBytes(0L))
        assertEquals("512 KB", formatCacheBytes(512L * 1024L))
        assertEquals("12.5 MB", formatCacheBytes((12.5 * 1024 * 1024).toLong()))
        assertEquals("1.50 GB", formatCacheBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }
}
