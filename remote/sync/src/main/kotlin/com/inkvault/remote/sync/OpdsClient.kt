package com.inkvault.remote.sync

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** One catalog entry inside an OPDS 1.2 Atom XML feed. */
data class OpdsEntry(
    val id: String,
    val title: String,
    val author: String? = null,
    val summary: String? = null,
    val acquisitionUrl: String? = null,
    val subsectionUrl: String? = null,
    val mimeType: String? = null,
) {
    /** True when this entry navigates into a sub-catalog rather than a direct file download. */
    val isNavigation: Boolean get() = subsectionUrl != null && acquisitionUrl == null
}

/** Parsed OPDS 1.2 Atom feed. */
data class OpdsFeed(
    val title: String,
    val entries: List<OpdsEntry>,
)

/**
 * Lightweight OPDS 1.2 Atom catalog client for Komga / Kavita / Calibre-Web / Lanraragi OPDS feeds.
 */
object OpdsClient {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val HTTP_OK_MIN = 200
    private const val HTTP_OK_MAX = 299
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_NOT_FOUND = 404

    /** Probes reachability and auth of an OPDS feed endpoint via HTTP GET. */
    fun probe(
        feedUrl: String,
        username: String? = null,
        password: CharArray? = null,
    ): ConnectionResult {
        return try {
            val conn = openConnection(feedUrl, username, password)
            try {
                when (conn.responseCode) {
                    in HTTP_OK_MIN..HTTP_OK_MAX -> ConnectionResult.Ok
                    HTTP_UNAUTHORIZED, HTTP_FORBIDDEN -> ConnectionResult.AuthFailed
                    HTTP_NOT_FOUND -> ConnectionResult.NotFound
                    else -> ConnectionResult.Unreachable
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: IOException) {
            ConnectionResult.Unreachable
        }
    }

    /** Fetches and parses an OPDS Atom XML feed at [feedUrl]. */
    fun fetchFeed(
        feedUrl: String,
        username: String? = null,
        password: CharArray? = null,
    ): OpdsFeed {
        val conn = openConnection(feedUrl, username, password)
        try {
            val code = conn.responseCode
            if (code == HTTP_UNAUTHORIZED || code == HTTP_FORBIDDEN) {
                throw IOException("OPDS authentication failed: HTTP $code")
            }
            if (code !in HTTP_OK_MIN..HTTP_OK_MAX) {
                throw IOException("OPDS request failed: HTTP $code")
            }
            val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return parseFeed(xml)
        } finally {
            conn.disconnect()
        }
    }

    /** Parses an OPDS 1.2 Atom XML document into [OpdsFeed]. */
    fun parseFeed(xml: String): OpdsFeed {
        if (xml.isBlank()) return OpdsFeed(title = "", entries = emptyList())
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        val root = doc.documentElement ?: return OpdsFeed(title = "", entries = emptyList())
        val feedTitle = root.directChildText("title").orEmpty()
        val entryNodes = root.getElementsByTagNameNS("*", "entry")
        val entries = ArrayList<OpdsEntry>(entryNodes.length)
        for (i in 0 until entryNodes.length) {
            val el = entryNodes.item(i) as? Element
            el?.let { parseEntryElement(it, i) }?.let { entries += it }
        }
        return OpdsFeed(title = feedTitle, entries = entries)
    }

    private fun parseEntryElement(el: Element, index: Int): OpdsEntry? {
        val title = el.directChildText("title") ?: return null
        val id = el.directChildText("id") ?: "entry-$index"
        val links = extractOpdsLinks(el)
        return OpdsEntry(
            id = id,
            title = title,
            author = el.authorName(),
            summary = el.directChildText("summary") ?: el.directChildText("content"),
            acquisitionUrl = links.acquisitionUrl,
            subsectionUrl = links.subsectionUrl,
            mimeType = links.mimeType,
        )
    }

    private fun openConnection(
        url: String,
        username: String?,
        password: CharArray?,
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/atom+xml, application/xml, text/xml")
        if (!username.isNullOrBlank()) {
            val creds = "$username:${password?.concatToString().orEmpty()}"
            val encoded = Base64.getEncoder().encodeToString(creds.toByteArray(Charsets.UTF_8))
            conn.setRequestProperty("Authorization", "Basic $encoded")
        }
        return conn
    }
}

private data class OpdsLinks(
    val acquisitionUrl: String?,
    val subsectionUrl: String?,
    val mimeType: String?,
)

private fun extractOpdsLinks(el: Element): OpdsLinks {
    var acquisitionUrl: String? = null
    var subsectionUrl: String? = null
    var mimeType: String? = null
    val links = el.getElementsByTagNameNS("*", "link")
    for (j in 0 until links.length) {
        val link = links.item(j) as? Element
        val href = link?.getAttribute("href").orEmpty()
        if (link != null && href.isNotBlank()) {
            val rel = link.getAttribute("rel").orEmpty()
            val type = link.getAttribute("type").orEmpty()
            if (rel.startsWith("http://opds-spec.org/acquisition") && acquisitionUrl == null) {
                acquisitionUrl = href
                mimeType = type.ifBlank { null }
            } else if ((rel == "subsection" || type.contains("profile=opds-catalog")) && subsectionUrl == null) {
                subsectionUrl = href
            }
        }
    }
    return OpdsLinks(acquisitionUrl, subsectionUrl, mimeType)
}

private fun Element.directChildText(localName: String): String? {
    val children = childNodes
    for (i in 0 until children.length) {
        val node = children.item(i) as? Element
        val name = node?.localName ?: node?.tagName
        if (node != null && name == localName) {
            return node.textContent?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
    return null
}

private fun Element.authorName(): String? {
    val authors = getElementsByTagNameNS("*", "author")
    if (authors.length == 0) return null
    val authorEl = authors.item(0) as? Element ?: return null
    return authorEl.directChildText("name")
}
