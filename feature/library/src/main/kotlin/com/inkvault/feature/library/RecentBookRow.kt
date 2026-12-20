package com.inkvault.feature.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.AbsxSignalDot
import com.inkvault.core.ui.tabular

private val RecentThumbWidth = 56.dp

/**
 * Compact horizontal row for the Recent history tab: left 2:3 thumbnail, middle title/position/
 * progress bar, and a one-tap Continue pill on the right.
 */
@Composable
internal fun RecentBookRow(
    book: LibraryBookUi,
    isSelected: Boolean,
    context: RowContext,
    modifier: Modifier = Modifier,
) {
    SelectableSurface(book, isSelected, context, modifier.heightIn(min = A11y.MinTouchTarget)) {
        Row(
            modifier = Modifier.padding(Space.Row),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.Row),
        ) {
            Box(Modifier.width(RecentThumbWidth)) {
                BookCover(book, Modifier.fillMaxWidth())
                SelectedMark(isSelected)
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Space.Tight),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.Tight),
                ) {
                    book.sourceSignal()?.let { signal ->
                        AbsxSignalDot(kind = signal, description = book.signalDescription())
                    }
                    Text(
                        text = book.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = book.positionLabel(),
                    style = MaterialTheme.typography.bodySmall.tabular(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FormatAndDate(book)
                book.progressFraction?.let { ReadingProgress(it) }
            }
            if (!context.selectionActive) {
                FilledTonalButton(
                    onClick = { context.onOpen(book) },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.heightIn(min = A11y.MinTouchTarget),
                ) {
                    Text(
                        text = stringResource(R.string.library_continue_reading_action),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
