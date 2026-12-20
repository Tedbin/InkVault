package com.inkvault.feature.remote

import android.net.Uri
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.inkvault.core.ui.Motion

/** Server list entry point the lead attaches to the app graph; MainActivity stays lead-owned. */
const val REMOTE_LIST_ROUTE = "remote"

/** Add-and-edit form; absent `serverId` means a new server; optional `host`/`label` prefill SMB (#47). */
const val REMOTE_FORM_ROUTE = "remote/form?serverId={serverId}&host={host}&label={label}"

/** Builds a navigation route to [ServerFormScreen] with optional edit id or LAN-discovered host/label prefill (#47). */
fun serverFormRoute(
    serverId: String? = null,
    host: String? = null,
    label: String? = null,
): String {
    val params = buildList {
        if (!serverId.isNullOrBlank()) add("serverId=${Uri.encode(serverId)}")
        if (!host.isNullOrBlank()) add("host=${Uri.encode(host)}")
        if (!label.isNullOrBlank()) add("label=${Uri.encode(label)}")
    }
    return if (params.isEmpty()) "remote/form" else "remote/form?${params.joinToString("&")}"
}

/** Folder browser for one file server, with its start folder as an optional argument. */
const val REMOTE_BROWSE_BASE = "remote/browse"
const val REMOTE_BROWSE_ROUTE = "remote/browse/{serverId}?path={path}"

/**
 * Browse route for a server, optionally starting below its root. The path rides
 * [Uri.encode]d so hostile names (`+`, encoded slashes, non-ASCII) survive as one
 * argument; the [BrowseViewModel] decodes it exactly once from the SavedStateHandle.
 */
fun browseRoute(serverId: String, path: String? = null): String {
    val base = "$REMOTE_BROWSE_BASE/$serverId"
    return if (path == null) base else "$base?path=${Uri.encode(path)}"
}

/**
 * Remote servers destination for the app-level NavHost.
 *
 * Issue #27: `REMOTE_FORM_ROUTE` uses a vertical modal enter/exit transition to distinguish
 * modal form creation/editing from horizontal Shared Axis X drill-down.
 */
fun NavGraphBuilder.remoteDestination(
    onOpenForm: (String?) -> Unit = {},
    onAddDiscovered: (DiscoveredSmbServer) -> Unit = { onOpenForm(null) },
    onFormDone: () -> Unit = {},
    onOpenBrowse: (String) -> Unit = {},
    onOpenBook: (String) -> Unit = {},
    onBrowseBack: () -> Unit = {},
    onListBack: (() -> Unit)? = null,
    paused: Boolean = false,
) {
    composable(REMOTE_LIST_ROUTE) {
        ServerListScreen(
            onAddServer = { onOpenForm(null) },
            onAddDiscovered = onAddDiscovered,
            onEditServer = { onOpenForm(it) },
            onOpenServer = onOpenBrowse,
            onBack = onListBack,
        )
    }
    composable(
        REMOTE_FORM_ROUTE,
        arguments = remoteFormArguments(),
        enterTransition = {
            slideInVertically(Motion.sharedAxisSlide()) { it / MODAL_SLIDE_DIVISOR } + fadeIn(Motion.sharedAxisFadeIn())
        },
        exitTransition = {
            fadeOut(Motion.sharedAxisFadeOut())
        },
        popEnterTransition = {
            fadeIn(Motion.sharedAxisFadeIn())
        },
        popExitTransition = {
            slideOutVertically(Motion.sharedAxisSlide()) { it / MODAL_SLIDE_DIVISOR } +
                fadeOut(Motion.sharedAxisFadeOut())
        },
    ) {
        ServerFormScreen(onDone = onFormDone)
    }
    composable(
        REMOTE_BROWSE_ROUTE,
        arguments = listOf(
            navArgument("serverId") { type = NavType.StringType },
            navArgument("path") {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            },
        ),
    ) {
        BrowseScreen(
            paused = paused,
            onOpenBook = onOpenBook,
            onBack = onBrowseBack,
        )
    }
}

private fun remoteFormArguments() = listOf("serverId", "host", "label").map { name ->
    navArgument(name) {
        type = NavType.StringType
        nullable = true
        defaultValue = null
    }
}

private const val MODAL_SLIDE_DIVISOR = 5
