package com.inkvault.core.scan

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Metadata extracted from a ComicRack-compatible `ComicInfo.xml` file embedded inside
 * comic archives (`.cbz`, `.zip`, `.cbr`, `.cb7`).
 */
data class ComicInfoMetadata(
    val title: String? = null,
    val series: String? = null,
    val number: String? = null,
    val volume: Int? = null,
    val year: Int? = null,
    val writer: String? = null,
    val penciller: String? = null,
    val publisher: String? = null,
    val summary: String? = null,
    val genre: String? = null,
    val tags: List<String> = emptyList(),
    val pageCount: Int? = null,
    val isManga: Boolean? = null,
) {
    /** Best human-readable display title derived from ComicInfo fields. */
    fun displayTitle(): String? {
        val cleanSeries = series?.trim()?.takeIf { it.isNotEmpty() }
        val cleanNumber = number?.trim()?.takeIf { it.isNotEmpty() }
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            cleanSeries != null && cleanNumber != null -> "$cleanSeries #$cleanNumber"
            cleanTitle != null -> cleanTitle
            cleanSeries != null -> cleanSeries
            else -> null
        }
    }
}

/**
 * Safe, XXE-hardened parser for `ComicInfo.xml` sidecars.
 */
object ComicInfoParser {

    /** Returns true if an archive entry path refers to a `ComicInfo.xml` metadata file. */
    fun isComicInfoEntry(entryName: String): Boolean {
        val base = entryName.replace('\\', '/').substringAfterLast('/')
        return base.equals("ComicInfo.xml", ignoreCase = true)
    }

    /**
     * Parses [xml] into [ComicInfoMetadata], or returns null if malformed or not a
     * `ComicInfo` document.
     */
    fun parse(xml: String): ComicInfoMetadata? =
        parse(xml.toByteArray(Charsets.UTF_8))

    /**
     * Parses raw UTF-8 [bytes] into [ComicInfoMetadata], or returns null if malformed.
     */
    fun parse(bytes: ByteArray): ComicInfoMetadata? {
        if (bytes.isEmpty()) return null
        return runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
            val root = doc.documentElement?.takeIf { it.tagName.equals("ComicInfo", ignoreCase = true) }
                ?: return@runCatching null

            val mangaRaw = root.childText("Manga")?.trim()
            val isManga = when {
                mangaRaw.equals("Yes", ignoreCase = true) ||
                    mangaRaw.equals("YesAndRightToLeft", ignoreCase = true) -> true
                mangaRaw.equals("No", ignoreCase = true) -> false
                else -> null
            }

            val rawTags = root.childText("Tags")
                ?.split(',', ';')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()

            ComicInfoMetadata(
                title = root.childText("Title"),
                series = root.childText("Series"),
                number = root.childText("Number"),
                volume = root.childText("Volume")?.toIntOrNull(),
                year = root.childText("Year")?.toIntOrNull(),
                writer = root.childText("Writer"),
                penciller = root.childText("Penciller"),
                publisher = root.childText("Publisher"),
                summary = root.childText("Summary"),
                genre = root.childText("Genre"),
                tags = rawTags,
                pageCount = root.childText("PageCount")?.toIntOrNull(),
                isManga = isManga,
            )
        }.getOrNull()
    }
}

private fun Element.childText(tag: String): String? {
    val nodes = getElementsByTagName(tag)
    if (nodes.length == 0) return null
    return nodes.item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}
