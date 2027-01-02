@file:Suppress("LongMethod", "MagicNumber")

package com.inkvault.feature.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.AbsxSignalDot
import com.inkvault.core.ui.GlassProgressBar
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.rememberHaptics
import com.inkvault.core.ui.tabular

private val RecentThumbWidth = 60.dp

/**
 * Rich frosted glass history row:
 * - Left 2:3 rounded cover
 * - Middle title + sleek progress bar + page position + relative time & source tag
 * - Right 1-tap inline favorite star + overflow menu (Mark finished / Remove from history)
 */
@Composable
internal fun RecentBookRow(
    book: LibraryBookUi,
    isSelected: Boolean,
    context: RowContext,
    onToggleFavorite: (() -> Unit)? = null,
    onMarkFinished: (() -> Unit)? = null,
    onRemoveFromHistory: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val glass = LocalInkGlass.current
    val haptics = rememberHaptics()
    var menuOpen by remember(book.path) { mutableStateOf(false) }
    val relTime = formatRelativeReadTime(book.lastReadAt)
    val metaLine = listOfNotNull(
        book.positionLabel(),
        relTime,
        book.shortSourceLabel(),
    ).filter { it.isNotBlank() }.joinToString(" · ")

    SelectableSurface(book, isSelected, context, modifier.heightIn(min = A11y.MinTouchTarget)) {
        Row(
            modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.width(RecentThumbWidth)) {
                BookCover(book, Modifier.fillMaxWidth(), shape = RoundedCornerShape(InkRadius.Poster))
                SelectedMark(isSelected)
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    book.sourceSignal()?.let { signal ->
                        AbsxSignalDot(kind = signal, description = book.signalDescription())
                    }
                    Text(
                        text = book.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(1.dp))
                GlassProgressBar(progress = book.progressFraction ?: 0f, height = 4.dp)
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!context.selectionActive) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (onToggleFavorite != null) {
                        IconButton(
                            onClick = {
                                haptics.select()
                                onToggleFavorite()
                            },
                            modifier = Modifier.size(40.dp),
                        ) {
                            val favIcon = if (book.isFavorite) {
                                Icons.Filled.Favorite
                            } else {
                                Icons.Outlined.FavoriteBorder
                            }
                            val favDesc = if (book.isFavorite) {
                                R.string.library_history_unstar
                            } else {
                                R.string.library_history_star
                            }
                            val favTint = if (book.isFavorite) {
                                glass.accentIce
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Icon(
                                imageVector = favIcon,
                                contentDescription = stringResource(favDesc),
                                tint = favTint,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    if (onRemoveFromHistory != null || onMarkFinished != null) {
                        Box {
                            IconButton(
                                onClick = { menuOpen = true },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.MoreVert,
                                    contentDescription = stringResource(R.string.library_history_more),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                if (onMarkFinished != null && book.readState != ReadState.FINISHED) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.library_mark_read)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.CheckCircle,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        onClick = {
                                            menuOpen = false
                                            onMarkFinished()
                                        },
                                    )
                                }
                                if (onRemoveFromHistory != null) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.library_history_remove_item)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.DeleteOutline,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        onClick = {
                                            menuOpen = false
                                            onRemoveFromHistory()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun formatRelativeReadTime(epochMs: Long?): String? {
    if (epochMs == null || epochMs <= 0L) return null
    val diffMs = (System.currentTimeMillis() - epochMs).coerceAtLeast(0L)
    val mins = diffMs / 60_000L
    return when {
        mins < 2L -> stringResource(R.string.library_time_just_now)
        mins < 60L -> stringResource(R.string.library_time_minutes_ago, mins.toInt())
        mins < 24L * 60L -> stringResource(R.string.library_time_hours_ago, (mins / 60L).toInt())
        else -> null
    }
}
