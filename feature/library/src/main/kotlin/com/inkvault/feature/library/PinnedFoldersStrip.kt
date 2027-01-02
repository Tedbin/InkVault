package com.inkvault.feature.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.LibraryAddCheck
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.GlassCircleBadge
import com.inkvault.core.ui.GlassSurface
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.rememberHaptics

/**
 * Horizontal "Pinned folders" quick-access strip rendered above the Comics shelf (#50).
 *
 * Only shown when at least one SMB folder is pinned and the setting is enabled; zero visual
 * footprint for local-only users. Supports tap to jump directly into the exact SMB subfolder and
 * long-press for Unpin / Rename alias / Add as library scan source.
 */
@Suppress("LongMethod")
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PinnedFoldersStrip(
    folders: List<PinnedFolderUi>,
    onOpenFolder: (serverId: String, path: String) -> Unit,
    onUnpin: (serverId: String, path: String) -> Unit,
    onRename: (serverId: String, path: String, newAlias: String) -> Unit,
    onToggleMount: (serverId: String, path: String, label: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (folders.isEmpty()) return
    val haptics = rememberHaptics()
    var renamingTarget by remember { mutableStateOf<PinnedFolderUi?>(null) }

    Column(
        modifier = modifier.fillMaxWidth().padding(bottom = Space.Gap),
        verticalArrangement = Arrangement.spacedBy(Space.Gap),
    ) {
        Text(
            text = stringResource(R.string.library_pinned_folders_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(Space.Gap),
            contentPadding = PaddingValues(end = Space.Edge),
        ) {
            items(folders, key = { "${it.serverId}:${it.path}" }) { folder ->
                var menuOpen by remember(folder.serverId, folder.path) { mutableStateOf(false) }
                val shape = RoundedCornerShape(InkRadius.Control)
                Box {
                    GlassSurface(
                        shape = shape,
                        modifier = Modifier
                            .heightIn(min = A11y.MinTouchTarget)
                            .widthIn(min = 128.dp, max = 210.dp)
                            .clip(shape)
                            .combinedClickable(
                                onClick = { onOpenFolder(folder.serverId, folder.path) },
                                onLongClick = {
                                    haptics.select()
                                    menuOpen = true
                                },
                            ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = folder.displayName,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Cloud,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = folder.serverLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.library_pinned_unpin)) },
                            leadingIcon = {
                                Icon(Icons.Outlined.PushPin, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                menuOpen = false
                                onUnpin(folder.serverId, folder.path)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.library_pinned_rename)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Outlined.DriveFileRenameOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                menuOpen = false
                                renamingTarget = folder
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (folder.isMounted) {
                                            R.string.library_pinned_unmount
                                        } else {
                                            R.string.library_pinned_mount
                                        },
                                    ),
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (folder.isMounted) {
                                        Icons.Outlined.LibraryAddCheck
                                    } else {
                                        Icons.Outlined.LibraryAdd
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onToggleMount(folder.serverId, folder.path, folder.displayName)
                            },
                        )
                    }
                }
            }
        }
    }

    val target = renamingTarget
    if (target != null) {
        var aliasText by remember(target) { mutableStateOf(target.displayName) }
        AlertDialog(
            onDismissRequest = { renamingTarget = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.library_pinned_rename_title)) },
            text = {
                OutlinedTextField(
                    value = aliasText,
                    onValueChange = { aliasText = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.library_pinned_rename_hint)) },
                    colors = InkDefaults.outlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRename(target.serverId, target.path, aliasText)
                        renamingTarget = null
                    },
                    colors = InkDefaults.filledButtonColors(),
                ) {
                    Text(stringResource(R.string.library_pinned_rename_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingTarget = null }) {
                    Text(stringResource(R.string.library_pinned_rename_cancel))
                }
            },
        )
    }
}

/**
 * Lightweight type filter chips (`All` / `Books` / `Remote folders`) shown in Favorites only when
 * both individual books and remote SMB directories are favorited (#51).
 */
@Composable
internal fun FavoriteTypeFilterRow(
    selected: FavoriteTypeFilter,
    onSelect: (FavoriteTypeFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Space.Edge, vertical = Space.Tight),
        horizontalArrangement = Arrangement.spacedBy(Space.Gap),
    ) {
        items(FavoriteTypeFilter.entries, key = { it.name }) { filter ->
            val isSelected = filter == selected
            val labelRes = when (filter) {
                FavoriteTypeFilter.ALL -> R.string.library_favorites_filter_all
                FavoriteTypeFilter.BOOKS -> R.string.library_favorites_filter_books
                FavoriteTypeFilter.REMOTE_FOLDERS -> R.string.library_favorites_filter_folders
            }
            FilterChip(
                selected = isSelected,
                onClick = {
                    if (!isSelected) haptics.select()
                    onSelect(filter)
                },
                label = { Text(stringResource(labelRes)) },
                colors = InkDefaults.filterChipColors(),
                border = InkDefaults.filterChipBorder(isSelected),
                modifier = Modifier.heightIn(min = A11y.MinTouchTarget),
            )
        }
    }
}

/**
 * Unified Favorites card for a favorited SMB directory (#51).
 */
@Suppress("LongMethod")
@Composable
internal fun FavoriteRemoteFolderRow(
    folder: FavoriteFolderUi,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Card)
    val safeServerLabel = folder.serverLabel.takeUnless {
        it.isBlank() || RAW_SERVER_UUID_REGEX.matches(it.trim())
    } ?: stringResource(R.string.library_source_nas_default)
    val subtitle = if (folder.path.isNotBlank() && folder.path != "/") {
        "$safeServerLabel · ${folder.path}"
    } else {
        safeServerLabel
    }
    GlassSurface(
        shape = shape,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(shape)
            .combinedClickable(onClick = onOpen),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassCircleBadge(
                icon = Icons.Rounded.Folder,
                tint = glass.accentIce,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = folder.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Cloud,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(12.dp),
                    )
                    // i18n-ignore: sanitized server label and relative path
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(
                onClick = onRemove,
                modifier = Modifier.size(A11y.MinTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = stringResource(R.string.library_favorites_remove_folder),
                    tint = glass.accentIce,
                )
            }
        }
    }
}

private val RAW_SERVER_UUID_REGEX = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
)
