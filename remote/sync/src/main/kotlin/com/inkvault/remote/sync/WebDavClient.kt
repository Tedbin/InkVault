package com.inkvault.remote.sync

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.TimeZone
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** One file or directory entry returned by a WebDAV `PROPFIND` response. */
data class WebDavEntry(
    val href: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L,
)

/**
 * Lightweight WebDAV (RFC 4918) client for directory listing (`PROPFIND` Depth: 1) and
 * connection probing against NAS / Alist / Nextcloud / Synology endpoints.
 */
object WebDavClient {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val HTTP_OK_MIN = 200
    private const val HTTP_OK_MAX = 299
    private const val HTTP_MULTI_STATUS = 207
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_NOT_FOUND = 404
    private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:">
  <d:prop>
    <d:displayname/>
    <d:resourcetype/>
    <d:getcontentlength/>
    <d:getlastmodified/>
  </d:prop>
</d:propfind>"""

    /** Probes reachability and authentication via `OPTIONS`. */
    fun probe(
        baseUrl: String,
        username: String? = null,
        password: CharArray? = null,
    ): ConnectionResult {
        return try {
            val conn = openConnection(baseUrl, method = "OPTIONS", username = username, password = password)
            try {
                when (conn.responseCode) {
                    in HTTP_OK_MIN..HTTP_OK_MAX, HTTP_MULTI_STATUS -> ConnectionResult.Ok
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

    /** Lists children of [path] under [baseUrl] via WebDAV `PROPFIND` (Depth: 1). */
    fun listDirectory(
        baseUrl: String,
        path: String = "/",
        username: String? = null,
        password: CharArray? = null,
    ): List<WebDavEntry> {
        val targetUrl = joinUrl(baseUrl, path)
        val conn = openConnection(targetUrl, method = "PROPFIND", username = username, password = password)
        conn.setRequestProperty("Depth", "1")
        conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8")
        conn.doOutput = true
        try {
            conn.outputStream.use { it.write(PROPFIND_BODY.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code == HTTP_UNAUTHORIZED || code == HTTP_FORBIDDEN) {
                throw IOException("WebDAV authentication failed: HTTP $code")
            }
            if (code !in HTTP_OK_MIN..HTTP_OK_MAX && code != HTTP_MULTI_STATUS) {
                throw IOException("WebDAV PROPFIND failed: HTTP $code")
            }
            val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val requestPath = runCatching { URL(targetUrl).path }.getOrDefault(path)
            return parseMultiStatus(xml, requestPath)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Parses a WebDAV `multistatus` XML body into [WebDavEntry] items, skipping the entry
     * that represents [requestPath] itself.
     */
    fun parseMultiStatus(xml: String, requestPath: String = "/"): List<WebDavEntry> {
        if (xml.isBlank()) return emptyList()
        val factory = secureXmlFactory()
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        val responses = doc.getElementsByTagNameNS("*", "response")
        val normRequest = normaliseHrefPath(requestPath)
        val out = ArrayList<WebDavEntry>(responses.length)
        for (i in 0 until responses.length) {
            val el = responses.item(i) as? Element
            el?.let { parseResponseElement(it, normRequest) }?.let { out += it }
        }
        return out
    }

    private fun parseResponseElement(el: Element, normRequest: String): WebDavEntry? {
        val rawHref = el.firstChildTextNS("href") ?: return null
        val decodedPath = normaliseHrefPath(rawHref)
        if (decodedPath == normRequest) return null
        val displayName = el.firstChildTextNS("displayname")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: decodedPath.trimEnd('/').substringAfterLast('/')
        if (displayName.isBlank()) return null
        return WebDavEntry(
            href = decodedPath,
            name = displayName,
            isDirectory = el.getElementsByTagNameNS("*", "collection").length > 0,
            sizeBytes = el.firstChildTextNS("getcontentlength")?.trim()?.toLongOrNull() ?: 0L,
            lastModifiedMs = parseHttpDate(el.firstChildTextNS("getlastmodified")),
        )
    }

    private fun openConnection(
        url: String,
        method: String,
        username: String?,
        password: CharArray?,
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.requestMethod = method
        if (!username.isNullOrBlank()) {
            val creds = "$username:${password?.concatToString().orEmpty()}"
            val encoded = Base64.getEncoder().encodeToString(creds.toByteArray(Charsets.UTF_8))
            conn.setRequestProperty("Authorization", "Basic $encoded")
        }
        return conn
    }
}

private fun secureXmlFactory(): DocumentBuilderFactory =
    DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        isXIncludeAware = false
        isExpandEntityReferences = false
    }

private fun joinUrl(baseUrl: String, path: String): String {
    val cleanBase = baseUrl.trimEnd('/')
    val cleanPath = path.trim()
    if (cleanPath.isEmpty() || cleanPath == "/") return "$cleanBase/"
    return if (cleanPath.startsWith("/")) "$cleanBase$cleanPath" else "$cleanBase/$cleanPath"
}

private fun normaliseHrefPath(href: String): String {
    val pathOnly = if (href.startsWith("http://") || href.startsWith("https://")) {
        runCatching { URL(href).path }.getOrDefault(href)
    } else {
        href
    }
    val decoded = runCatching { URLDecoder.decode(pathOnly, "UTF-8") }.getOrDefault(pathOnly)
    val trimmed = decoded.trimEnd('/')
    return if (trimmed.isEmpty()) "/" else trimmed
}

private fun Element.firstChildTextNS(localName: String): String? {
    val nodes = getElementsByTagNameNS("*", localName)
    if (nodes.length == 0) return null
    return nodes.item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}

private fun parseHttpDate(raw: String?): Long {
    if (raw.isNullOrBlank()) return 0L
    val formats = listOf("EEE, dd MMM yyyy HH:mm:ss zzz", "yyyy-MM-dd'T'HH:mm:ss'Z'")
    for (pattern in formats) {
        val parsed = runCatching {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }.parse(raw)?.time
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return 0L
}
