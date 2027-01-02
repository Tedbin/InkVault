package com.inkvault.feature.library

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.GlassProgressBar
import com.inkvault.core.ui.GlassSurface
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.tabular

/** One cell of the Comics grid: a single book, or a collection/series collapsed into a stack. */
internal sealed interface ShelfEntry {
    val key: String

    data class One(val book: LibraryBookUi) : ShelfEntry {
        override val key get() = book.path
    }

    data class Stack(val series: String, val books: List<LibraryBookUi>) : ShelfEntry {
        override val key get() = "series:$series"
    }
}

/**
 * Collapses the issues of one series into a single stack, in the order the grid already had them.
 */
internal fun List<LibraryBookUi>.stacked(): List<ShelfEntry> {
    val bySeries = filter { it.series != null }.groupBy { it.series!! }
    val placed = HashSet<String>()
    return mapNotNull { book ->
        val series = book.series
        val run = series?.let { bySeries[it] }
        when {
            run == null || run.size < 2 -> ShelfEntry.One(book)
            placed.add(series) -> ShelfEntry.Stack(series, run)
            else -> null
        }
    }
}

/**
 * Scalable large-library grouping: groups books by explicit [LibraryBookUi.series] or else by
 * parent folder name so hundreds/thousands of comics collapse into clean, navigable stacks.
 */
internal fun List<LibraryBookUi>.groupedIntoCollections(): List<ShelfEntry> {
    val keyed = map { book -> book to book.collectionGroupName() }
    val byGroup = keyed.mapNotNull { (book, name) -> name?.let { it to book } }
        .groupBy({ it.first }, { it.second })
    val placed = HashSet<String>()
    return keyed.mapNotNull { (book, group) ->
        val run = group?.let { byGroup[it] }
        when {
            run == null || run.size < 2 -> ShelfEntry.One(book)
            placed.add(group) -> ShelfEntry.Stack(group, run)
            else -> null
        }
    }
}

internal fun LibraryBookUi.collectionGroupName(): String? {
    series?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val decoded = runCatching { Uri.decode(path) }.getOrDefault(path)
    val withoutFile = decoded.substringBeforeLast('/', missingDelimiterValue = "")
    val folder = withoutFile.substringAfterLast('/').substringAfterLast(':').trim()
    return folder.takeIf { it.isNotEmpty() && !it.equals("primary", ignoreCase = true) }
}

/**
 * A collection/series as a frosted glass stack of covers: fanned glass edges peeking behind the
 * top cover, completion progress bar, and unread/total volume summary.
 */
@Suppress("LongMethod")
@Composable
internal fun SeriesCard(stack: ShelfEntry.Stack, onOpen: (String) -> Unit, modifier: Modifier) {
    val top = stack.books.firstOrNull { it.readState == ReadState.IN_PROGRESS }
        ?: stack.books.firstOrNull { it.readState == ReadState.UNREAD }
        ?: stack.books.first()
    val read = stack.books.count { it.readState == ReadState.FINISHED }
    val unread = stack.books.count { it.readState != ReadState.FINISHED }
    val progress = if (stack.books.isNotEmpty()) read.toFloat() / stack.books.size else 0f
    val glass = LocalInkGlass.current
    val cardShape = RoundedCornerShape(InkRadius.Card)
    val coverShape = RoundedCornerShape(InkRadius.Poster)
    GlassSurface(
        shape = cardShape,
        modifier = modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { onOpen(stack.series) },
    ) {
        Column(Modifier.padding(8.dp)) {
            Box(Modifier.padding(top = STACK_REVEAL)) {
                repeat(2) { depth ->
                    Box(
                        Modifier
                            .matchParentSize()
                            .graphicsLayer {
                                translationY = -STACK_REVEAL.toPx() * (depth + 1) / 2
                                scaleX = 1f - STACK_SHRINK * (depth + 1)
                            }
                            .clip(coverShape)
                            .background(glass.cardFill)
                            .border(InkDefaults.HairlineWidth, glass.cardBorder, coverShape),
                    )
                }
                BookCover(top, Modifier.fillMaxWidth(), shape = coverShape)
            }
            if (progress > 0f) {
                Spacer(Modifier.height(6.dp))
                GlassProgressBar(progress = progress, height = 3.dp)
            }
            Column(
                Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    stack.series,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (unread == 0) {
                        stringResource(R.string.library_collection_all_read, stack.books.size)
                    } else {
                        stringResource(R.string.library_collection_unread_summary, unread, stack.books.size)
                    },
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val STACK_REVEAL = 8.dp
private const val STACK_SHRINK = 0.06f
