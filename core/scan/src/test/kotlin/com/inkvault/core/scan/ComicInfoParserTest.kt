package com.inkvault.core.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComicInfoParserTest {

    @Test
    fun `detects ComicInfo xml entry names case insensitively`() {
        assertTrue(ComicInfoParser.isComicInfoEntry("ComicInfo.xml"))
        assertTrue(ComicInfoParser.isComicInfoEntry("vol01/comicinfo.XML"))
        assertFalse(ComicInfoParser.isComicInfoEntry("001.jpg"))
    }

    @Test
    fun `parses valid ComicInfo xml document`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo>
              <Title>The Beginning</Title>
              <Series>Dungeon Meshi</Series>
              <Number>01</Number>
              <Volume>1</Volume>
              <Year>2015</Year>
              <Writer>Ryoko Kui</Writer>
              <Publisher>Kadokawa</Publisher>
              <Genre>Fantasy</Genre>
              <Tags>cooking, adventure, seinen</Tags>
              <PageCount>196</PageCount>
              <Manga>YesAndRightToLeft</Manga>
            </ComicInfo>
        """.trimIndent()
        val meta = ComicInfoParser.parse(xml)
        assertNotNull(meta)
        assertEquals("Dungeon Meshi #01", meta!!.displayTitle())
        assertEquals("Ryoko Kui", meta.writer)
        assertEquals(196, meta.pageCount)
        assertEquals(true, meta.isManga)
        assertEquals(listOf("cooking", "adventure", "seinen"), meta.tags)
    }

    @Test
    fun `returns null for malformed or unrelated xml`() {
        assertNull(ComicInfoParser.parse(""))
        assertNull(ComicInfoParser.parse("<OtherRoot><Title>X</Title></OtherRoot>"))
        assertNull(ComicInfoParser.parse("<ComicInfo><unclosed>"))
    }
}
