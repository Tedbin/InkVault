@file:Suppress("MatchingDeclarationName")

package com.inkvault.feature.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One full-text search hit inside a PDF document (#44). */
data class PdfSearchHit(
    val pageIndex: Int,
    val snippet: String,
    val matchCount: Int,
)

private const val SNIPPET_RADIUS = 36

/**
 * Pure case-insensitive full-text search over extracted PDF page text (#44).
 *
 * Returns one [PdfSearchHit] per matching page with a trimmed surrounding snippet and the
 * number of non-overlapping occurrences on that page.
 */
internal fun searchPdfPages(
    pageTexts: List<String>,
    query: String,
): List<PdfSearchHit> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val hits = ArrayList<PdfSearchHit>()
    for ((index, raw) in pageTexts.withIndex()) {
        if (raw.isEmpty()) continue
        var count = 0
        var firstPos = -1
        var searchFrom = 0
        while (true) {
            val pos = raw.indexOf(needle, startIndex = searchFrom, ignoreCase = true)
            if (pos < 0) break
            if (firstPos < 0) firstPos = pos
            count++
            searchFrom = pos + needle.length
        }
        if (count > 0 && firstPos >= 0) {
            val start = (firstPos - SNIPPET_RADIUS).coerceAtLeast(0)
            val end = (firstPos + needle.length + SNIPPET_RADIUS).coerceAtMost(raw.length)
            val snippet = raw.substring(start, end).replace('\n', ' ').trim()
            hits += PdfSearchHit(pageIndex = index, snippet = snippet, matchCount = count)
        }
    }
    return hits
}

/**
 * Compact floating PDF search bar with match navigation and one-tap snippet copy (#44).
 */
@Suppress("LongMethod")
@Composable
internal fun PdfSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    hits: List<PdfSearchHit>,
    activeHitIndex: Int,
    onPrevHit: () -> Unit,
    onNextHit: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    val prevDesc = stringResource(R.string.reader_search_prev)
    val nextDesc = stringResource(R.string.reader_search_next)
    val copyDesc = stringResource(R.string.reader_search_copy)
    val closeDesc = stringResource(R.string.reader_close)
    val activeHit = hits.getOrNull(activeHitIndex)

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        tonalElevation = 4.dp,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = { Text(stringResource(R.string.reader_search_hint)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onPrevHit,
                    enabled = hits.isNotEmpty(),
                    modifier = Modifier.semantics { contentDescription = prevDesc },
                ) {
                    Icon(Icons.Filled.KeyboardArrowUp, contentDescription = null)
                }
                IconButton(
                    onClick = onNextHit,
                    enabled = hits.isNotEmpty(),
                    modifier = Modifier.semantics { contentDescription = nextDesc },
                ) {
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.semantics { contentDescription = closeDesc },
                ) {
                    Icon(Icons.Filled.Close, contentDescription = null)
                }
            }
            if (query.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val statusText = if (hits.isEmpty()) {
                        stringResource(R.string.reader_search_no_results)
                    } else {
                        stringResource(R.string.reader_search_match_count, activeHitIndex + 1, hits.size)
                    }
                    Text(
                        text = activeHit?.snippet ?: statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (activeHit != null) {
                        IconButton(
                            onClick = { clipboard.setText(AnnotatedString(activeHit.snippet)) },
                            modifier = Modifier.semantics { contentDescription = copyDesc },
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null)
                        }
                    }
                }
            }
        }
    }
}
