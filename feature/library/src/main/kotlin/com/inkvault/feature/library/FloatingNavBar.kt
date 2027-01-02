package com.inkvault.feature.library

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.DockDestination
import com.inkvault.core.ui.FloatingGlassDock
import com.inkvault.core.ui.FloatingGlassDockClearance

/**
 * Floating translucent glass bottom dock for standalone [LibraryScreen] previews/tests.
 * Delegates to [FloatingGlassDock] with zero layout-size animations for 120 Hz stability (#20).
 */
@Composable
internal fun FloatingNavBar(
    selected: HomeSection,
    onSelect: (HomeSection) -> Unit,
    modifier: Modifier = Modifier,
    onOpenRemote: () -> Unit = {},
) {
    val remoteLabel = stringResource(R.string.library_section_remote)
    val items = buildList {
        HomeSection.entries.forEach { section ->
            add(
                DockDestination(
                    id = section.name,
                    label = section.label(),
                    icon = section.icon(selected = false),
                    selectedIcon = section.icon(selected = true),
                ),
            )
        }
        add(
            DockDestination(
                id = REMOTE_DOCK_ID,
                label = remoteLabel,
                icon = Icons.Outlined.Cloud,
            ),
        )
    }
    FloatingGlassDock(
        items = items,
        selectedId = selected.name,
        onSelect = { id ->
            if (id == REMOTE_DOCK_ID) {
                onOpenRemote()
            } else {
                HomeSection.entries.firstOrNull { it.name == id }?.let(onSelect)
            }
        },
        modifier = modifier,
    )
}

private const val REMOTE_DOCK_ID = "REMOTE"

/** How far a list must pad its end to scroll clear of the bottom bar; zero without one. */
internal val LocalFloatingBarClearance = compositionLocalOf { 0.dp }

/** The bottom dock's height above the system navigation bar, plus clearance margin. */
internal val FloatingBarClearance: Dp = FloatingGlassDockClearance
