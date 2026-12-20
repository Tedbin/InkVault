package com.inkvault.feature.reader

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.inkvault.model.TocEntry
import kotlinx.coroutines.launch
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.inkvault.core.ui.AbsxShimmerPlaceholder
import com.inkvault.core.ui.Ink
import com.inkvault.core.ui.tabular

private const val GRID_COLUMNS = 3
private const val GRID_THUMB_WIDTH_PX = 240
private const val MAX_PAGE_INPUT_DIGITS = 6
private const val DIALOG_WIDTH_FRACTION = 0.94f
private const val PAGE_BADGE_ALPHA = 0.65f
private const val THUMB_ASPECT_RATIO = 2f / 3f

/**
 * Pure resolution for Android system back presses inside the reader:
 * 1. If a bottom quick-settings panel is expanded, collapse the panel.
 * 2. Else if the reader chrome HUD is visible, hide the HUD.
 * 3. Else allow back navigation to exit the reader.
 */
internal enum class ReaderBackAction { CLOSE_PANEL, HIDE_CHROME, EXIT_READER }

internal fun resolveReaderBackAction(
    activePanelOpen: Boolean,
    chromeVisible: Boolean,
): ReaderBackAction = when {
    activePanelOpen -> ReaderBackAction.CLOSE_PANEL
    chromeVisible -> ReaderBackAction.HIDE_CHROME
    else -> ReaderBackAction.EXIT_READER
}

/** Parses a 1-based user page input string into a valid 0-based page index, or null if invalid. */
internal fun parseJumpPageInput(input: String, pageCount: Int): Int? {
    if (pageCount <= 0) return null
    val oneBased = input.trim().toIntOrNull() ?: return null
    if (oneBased !in 1..pageCount) return null
    return oneBased - 1
}

@Composable
internal fun JumpToPageDialog(
    currentPage: Int,
    pageCount: Int,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by rememberSaveable(currentPage) { mutableStateOf("${currentPage + 1}") }
    val targetIndex = parseJumpPageInput(input, pageCount)

    fun commit() {
        val index = parseJumpPageInput(input, pageCount) ?: return
        onJump(index)
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reader_jump_page_title)) },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { next -> input = next.filter(Char::isDigit).take(MAX_PAGE_INPUT_DIGITS) },
                label = { Text(stringResource(R.string.reader_jump_page_hint, pageCount)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(onGo = { commit() }),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = ::commit, enabled = targetIndex != null) {
                Text(stringResource(R.string.reader_jump_page_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.reader_jump_page_cancel))
            }
        },
    )
}

@Composable
internal fun ThumbnailGridDialog(
    pageCount: Int,
    currentPage: Int,
    bookId: String,
    strip: suspend (index: Int, width: Int) -> Bitmap?,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialIndex = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = initialIndex)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier
                .fillMaxWidth(DIALOG_WIDTH_FRACTION)
                .heightIn(max = 640.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                ThumbnailGridHeader(currentPage = currentPage, pageCount = pageCount, onDismiss = onDismiss)
                LazyVerticalGrid(
                    columns = GridCells.Fixed(GRID_COLUMNS),
                    state = gridState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(pageCount, key = { "$bookId:$it" }) { index ->
                        ThumbnailGridCell(
                            index = index,
                            selected = index == currentPage,
                            bookId = bookId,
                            strip = strip,
                            onClick = {
                                onJump(index)
                                onDismiss()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ThumbnailGridHeader(currentPage: Int, pageCount: Int, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.reader_pages_grid_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.reader_page_indicator, currentPage + 1, pageCount),
            style = MaterialTheme.typography.labelLarge.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.reader_close),
            )
        }
    }
}

@Composable
private fun ThumbnailGridCell(
    index: Int,
    selected: Boolean,
    bookId: String,
    strip: suspend (index: Int, width: Int) -> Bitmap?,
    onClick: () -> Unit,
) {
    val thumb by produceState<Bitmap?>(initialValue = null, key1 = bookId, key2 = index) {
        value = strip(index, GRID_THUMB_WIDTH_PX)
    }
    val shape = RoundedCornerShape(10.dp)
    val borderColor = if (selected) Ink.Accent else MaterialTheme.colorScheme.outlineVariant
    val borderWidth = if (selected) 2.dp else 1.dp
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(THUMB_ASPECT_RATIO)
            .clip(shape)
            .border(BorderStroke(borderWidth, borderColor), shape)
            .clickable(onClick = onClick),
    ) {
        val bitmap = thumb
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            AbsxShimmerPlaceholder(modifier = Modifier.fillMaxSize())
        }
        Surface(
            color = if (selected) Ink.Accent else Color.Black.copy(alpha = PAGE_BADGE_ALPHA),
            shape = RoundedCornerShape(6.dp),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(6.dp),
        ) {
            Text(
                text = (index + 1).toString(),
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = if (selected) Color.Black else Color.White,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

/** Long-press single-page action sheet: save original, share, set as cover, page info (#38). */
@Composable
@Suppress("LongMethod")
internal fun PageActionsDialog(
    pageIndex: Int,
    pageCount: Int,
    onExport: suspend (Int) -> Uri?,
    onSetCover: (suspend (Int) -> Boolean)?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val savedMsg = stringResource(R.string.reader_page_saved)
    val coverSetMsg = stringResource(R.string.reader_cover_updated)
    val failedMsg = stringResource(R.string.reader_page_action_failed)
    val shareTitle = stringResource(R.string.reader_action_share_page)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.reader_page_actions_title, pageIndex + 1, pageCount))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PageActionRow(
                    icon = Icons.Outlined.SaveAlt,
                    label = stringResource(R.string.reader_action_save_original),
                    onClick = {
                        scope.launch {
                            val uri = onExport(pageIndex)
                            Toast.makeText(
                                context,
                                if (uri != null) savedMsg else failedMsg,
                                Toast.LENGTH_SHORT,
                            ).show()
                            onDismiss()
                        }
                    },
                )
                PageActionRow(
                    icon = Icons.Outlined.Share,
                    label = shareTitle,
                    onClick = {
                        scope.launch {
                            val uri = onExport(pageIndex)
                            if (uri != null) {
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/*"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, shareTitle))
                            } else {
                                Toast.makeText(context, failedMsg, Toast.LENGTH_SHORT).show()
                            }
                            onDismiss()
                        }
                    },
                )
                if (onSetCover != null) {
                    PageActionRow(
                        icon = Icons.Outlined.Image,
                        label = stringResource(R.string.reader_action_set_cover),
                        onClick = {
                            scope.launch {
                                val ok = onSetCover(pageIndex)
                                Toast.makeText(
                                    context,
                                    if (ok) coverSetMsg else failedMsg,
                                    Toast.LENGTH_SHORT,
                                ).show()
                                onDismiss()
                            }
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.reader_jump_page_cancel))
            }
        },
    )
}

@Composable
private fun PageActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** Direct TOC modal opened from the PDF top bar (#39). */
@Composable
internal fun ReaderTocDialog(
    toc: List<TocEntry>,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reader_contents)) },
        text = {
            if (toc.isEmpty()) {
                Text(
                    stringResource(R.string.reader_toc_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                TocPanel(entries = toc, onJump = { page -> onJump(page); onDismiss() })
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.reader_jump_page_cancel))
            }
        },
    )
}
