package com.inkvault.feature.library

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass

/**
 * The buttons under an empty state: what would actually change it, and nothing else.
 *
 * No folder or server yet: connect SMB/NAS, add a local folder, or open a single file (UI Spec §4.1).
 * Folders that yielded nothing, or could not be read: rescan, or add another.
 * Empty Documents tab or empty Local source filter: direct add-folder and open-file CTAs.
 */
@Suppress("LongMethod")
@Composable
internal fun EmptyActions(
    reason: LibraryEmptyReason,
    section: HomeSection = HomeSection.COMICS,
    sourceFilter: LibrarySourceFilter = LibrarySourceFilter.All,
    onAddLocation: () -> Unit,
    onOpenRemote: () -> Unit = {},
    onBrowseLibrary: () -> Unit = {},
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
) {
    val addFolder = stringResource(R.string.library_empty_no_locations_action)
    val openFile = stringResource(R.string.library_empty_open_file_action)
    when (reason) {
        LibraryEmptyReason.NO_LOCATIONS -> {
            EmptyButton(
                stringResource(R.string.library_empty_connect_remote_action),
                Icons.Outlined.Cloud,
                style = EmptyButtonStyle.PRIMARY,
                onClick = onOpenRemote,
            )
            EmptyButton(
                addFolder,
                Icons.Outlined.CreateNewFolder,
                style = EmptyButtonStyle.OUTLINED,
                onClick = onAddLocation,
            )
            EmptyButton(
                openFile,
                Icons.Outlined.FileOpen,
                style = EmptyButtonStyle.TEXT,
                onClick = onOpenFile,
            )
        }
        LibraryEmptyReason.LIBRARY_EMPTY, LibraryEmptyReason.SCAN_FAILED -> {
            EmptyButton(
                stringResource(R.string.library_empty_rescan_action),
                Icons.Outlined.Refresh,
                style = EmptyButtonStyle.PRIMARY,
                onClick = onRescan,
            )
            EmptyButton(
                addFolder,
                Icons.Outlined.CreateNewFolder,
                style = EmptyButtonStyle.OUTLINED,
                onClick = onAddLocation,
            )
        }
        LibraryEmptyReason.SECTION_EMPTY -> {
            if (section == HomeSection.FAVORITES) {
                EmptyButton(
                    stringResource(R.string.library_empty_browse_library_action),
                    Icons.Outlined.AutoStories,
                    style = EmptyButtonStyle.PRIMARY,
                    onClick = onBrowseLibrary,
                )
                EmptyButton(
                    stringResource(R.string.library_empty_connect_remote_action),
                    Icons.Outlined.Cloud,
                    style = EmptyButtonStyle.OUTLINED,
                    onClick = onOpenRemote,
                )
            } else if (sourceFilter == LibrarySourceFilter.Local) {
                EmptyButton(
                    addFolder,
                    Icons.Outlined.CreateNewFolder,
                    style = EmptyButtonStyle.PRIMARY,
                    onClick = onAddLocation,
                )
                EmptyButton(
                    openFile,
                    Icons.Outlined.FileOpen,
                    style = EmptyButtonStyle.OUTLINED,
                    onClick = onOpenFile,
                )
            }
        }
        else -> Unit
    }
}

private enum class EmptyButtonStyle { PRIMARY, OUTLINED, TEXT }

@Composable
private fun EmptyButton(
    label: String,
    icon: ImageVector,
    style: EmptyButtonStyle,
    onClick: () -> Unit,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    val modifier = Modifier.heightIn(min = BigButtonHeight)
    val padding = ButtonDefaults.ButtonWithIconContentPadding
    val content: @Composable () -> Unit = {
        Icon(icon, contentDescription = null)
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(label)
    }
    when (style) {
        EmptyButtonStyle.PRIMARY -> Button(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            colors = ButtonDefaults.buttonColors(
                containerColor = glass.ctaFill,
                contentColor = glass.ctaContent,
            ),
            contentPadding = padding,
        ) { content() }
        EmptyButtonStyle.OUTLINED -> OutlinedButton(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = glass.pillFill,
                contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
            ),
            border = BorderStroke(InkDefaults.HairlineWidth, glass.cardBorder),
            contentPadding = padding,
        ) { content() }
        EmptyButtonStyle.TEXT -> TextButton(onClick, modifier) { content() }
    }
}

private val BigButtonHeight = 52.dp
