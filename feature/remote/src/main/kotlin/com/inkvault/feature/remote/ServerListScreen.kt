@file:Suppress("TooManyFunctions")

package com.inkvault.feature.remote

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.FolderShared
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import com.inkvault.core.ui.AbsxShimmerPlaceholder
import com.inkvault.core.ui.AbsxSignalDot
import com.inkvault.core.ui.AbsxSignalKind
import com.inkvault.core.ui.GlassCircleBadge
import com.inkvault.core.ui.GlassDivider
import com.inkvault.core.ui.GlassGroupCard
import com.inkvault.core.ui.GlassIconButton
import com.inkvault.core.ui.GlassSurface
import com.inkvault.core.ui.InkBackdrop
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.PageHeader
import com.inkvault.core.ui.PageTitle
import com.inkvault.core.ui.tabular
import com.inkvault.remote.sync.FtpServer
import com.inkvault.remote.sync.KavitaServer
import com.inkvault.remote.sync.KomgaServer
import com.inkvault.remote.sync.OpdsServer
import com.inkvault.remote.sync.WebDavServer
import com.inkvault.remote.sync.RemoteKind
import com.inkvault.remote.sync.RemoteServer
import com.inkvault.remote.sync.SmbServer

/**
 * Server list styled with Ink Editorial OLED v2: flat tonal panels, `1dp` hairlines,
 * restrained semantic status dots, tabular numerals, and an on-demand LAN discovery section.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerListScreen(
    viewModel: ServerListViewModel = hiltViewModel(),
    onAddServer: () -> Unit = {},
    onAddDiscovered: (DiscoveredSmbServer) -> Unit = { onAddServer() },
    onEditServer: (String) -> Unit = {},
    onOpenServer: (String) -> Unit = {},
    onBack: (() -> Unit)? = null,
    headerTitle: String? = null,
    onOpenLocalFile: (() -> Unit)? = null,
    onAddLocalFolder: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    bottomClearance: Dp = 0.dp,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<RemoteServer?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredSmbServer>>(emptyList()) }

    val context = LocalContext.current
    val discoverer = remember(context) { LanSmbDiscovery(context.applicationContext) }
    LaunchedEffect(scanning) {
        if (!scanning) return@LaunchedEffect
        discovered = emptyList()
        discoverer.discover().collect { servers ->
            discovered = servers
        }
    }

    val refreshLabel = stringResource(R.string.remote_refresh)
    val addLabel = stringResource(R.string.remote_add_server)
    val backLabel = stringResource(R.string.remote_browse_up)
    val resolvedTitle = headerTitle ?: stringResource(R.string.remote_title)

    InkBackdrop(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                PageHeader(
                    modifier = Modifier.statusBarsPadding(),
                    showDivider = true,
                    navigation = {
                        if (onBack != null) {
                            GlassIconButton(onClick = onBack, contentDescription = backLabel) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                            }
                        }
                    },
                    actions = {
                        GlassIconButton(
                            onClick = viewModel::refresh,
                            enabled = !refreshing,
                            contentDescription = refreshLabel,
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null)
                        }
                        GlassIconButton(
                            onClick = onAddServer,
                            contentDescription = addLabel,
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null)
                        }
                        if (onOpenSettings != null) {
                            GlassIconButton(
                                onClick = onOpenSettings,
                                contentDescription = stringResource(R.string.remote_open_settings),
                            ) {
                                Icon(Icons.Outlined.Settings, contentDescription = null)
                            }
                        }
                    },
                ) {
                    PageTitle(resolvedTitle)
                }
            },
        ) { padding ->
            RefreshableContent(
                refreshing = refreshing,
                state = state,
                scanning = scanning,
                discovered = discovered,
                bottomClearance = bottomClearance,
                onOpenLocalFile = onOpenLocalFile,
                onAddLocalFolder = onAddLocalFolder,
                onToggleScan = { scanning = !scanning },
                onAddDiscovered = onAddDiscovered,
                onRefresh = viewModel::refresh,
                onRetry = viewModel::retry,
                onEditServer = onEditServer,
                onOpenServer = onOpenServer,
                onDelete = { pendingDelete = it },
                modifier = Modifier.padding(padding),
            )
        }
    }

    pendingDelete?.let { server ->
        DeleteConfirmDialog(
            name = serverLabel(server),
            onConfirm = {
                viewModel.deleteServer(server.id)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun RefreshableContent(
    refreshing: Boolean,
    state: ServerListState,
    scanning: Boolean,
    discovered: List<DiscoveredSmbServer>,
    bottomClearance: Dp,
    onOpenLocalFile: (() -> Unit)?,
    onAddLocalFolder: (() -> Unit)?,
    onToggleScan: () -> Unit,
    onAddDiscovered: (DiscoveredSmbServer) -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onEditServer: (String) -> Unit,
    onOpenServer: (String) -> Unit,
    onDelete: (RemoteServer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val pullState = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        state = pullState,
        modifier = modifier.fillMaxSize(),
    ) {
        when (state) {
            ServerListState.Loading -> DelayedServerLoadingPane()
            ServerListState.Failed -> FailedPane(onRetry = onRetry)
            is ServerListState.Ready -> {
                ServerRows(
                    servers = state.servers,
                    scanning = scanning,
                    discovered = discovered,
                    bottomClearance = bottomClearance,
                    onOpenLocalFile = onOpenLocalFile,
                    onAddLocalFolder = onAddLocalFolder,
                    onToggleScan = onToggleScan,
                    onAddDiscovered = onAddDiscovered,
                    onEdit = onEditServer,
                    onOpen = onOpenServer,
                    onDelete = onDelete,
                )
            }
        }
    }
}

@Composable
private fun DelayedServerLoadingPane() {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(SERVER_LOADING_GRACE_MS)
        visible = true
    }
    if (visible) {
        LoadingPane()
    }
}

private const val SERVER_LOADING_GRACE_MS = 150L

@Composable
private fun LoadingPane() {
    val label = stringResource(R.string.remote_loading)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .semantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        repeat(4) {
            AbsxShimmerPlaceholder(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(68.dp),
            )
        }
    }
}

@Composable
private fun FailedPane(onRetry: () -> Unit) {
    val label = stringResource(R.string.remote_retry)
    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.remote_load_failed),
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = onRetry,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .semantics { contentDescription = label },
        ) {
            Text(label)
        }
    }
}

@Composable
@Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
private fun ServerRows(
    servers: List<RemoteServer>,
    scanning: Boolean,
    discovered: List<DiscoveredSmbServer>,
    bottomClearance: Dp,
    onOpenLocalFile: (() -> Unit)?,
    onAddLocalFolder: (() -> Unit)?,
    onToggleScan: () -> Unit,
    onAddDiscovered: (DiscoveredSmbServer) -> Unit,
    onEdit: (String) -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (RemoteServer) -> Unit,
) {
    val deleteLabel = stringResource(R.string.remote_delete)
    val editLabel = stringResource(R.string.remote_edit)
    val showLocalSources = onOpenLocalFile != null || onAddLocalFolder != null

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 14.dp,
            bottom = 16.dp + bottomClearance,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (showLocalSources) {
            item(key = "remote-section-label") {
                Text(
                    text = stringResource(R.string.remote_section_servers),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
        if (servers.isEmpty()) {
            item(key = "empty") {
                GlassSurface(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.remote_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
        } else {
            item(key = "saved-servers-group") {
                GlassGroupCard {
                    servers.forEachIndexed { index, server ->
                        val label = serverLabel(server)
                        val subtitle = serverSubtitle(server)
                        val signal = when (server) {
                            is SmbServer -> if (server.isGuest) AbsxSignalKind.WARNING else AbsxSignalKind.ONLINE
                            is FtpServer -> if (server.useTls) AbsxSignalKind.ONLINE else AbsxSignalKind.WARNING
                            is WebDavServer, is OpdsServer -> AbsxSignalKind.ONLINE
                            is KomgaServer, is KavitaServer -> AbsxSignalKind.OFFLINE_READY
                        }
                        val open = {
                            if (server.kind.isBrowsable()) onOpen(server.id) else onEdit(server.id)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 68.dp)
                                .clickable(role = Role.Button) { open() }
                                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GlassCircleBadge(icon = serverIcon(server.kind))
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    AbsxSignalDot(kind = signal)
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.bodyLarge.tabular(),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val moreLabel = stringResource(R.string.remote_browse_more)
                            var rowMenuOpen by remember(server.id) { mutableStateOf(false) }
                            Box {
                                IconButton(
                                    onClick = { rowMenuOpen = true },
                                    modifier = Modifier.semantics {
                                        contentDescription = moreLabel
                                    },
                                ) {
                                    Icon(
                                        Icons.Filled.MoreVert,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                DropdownMenu(
                                    expanded = rowMenuOpen,
                                    onDismissRequest = { rowMenuOpen = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(editLabel) },
                                        leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                                        onClick = {
                                            rowMenuOpen = false
                                            onEdit(server.id)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(deleteLabel) },
                                        leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                                        onClick = {
                                            rowMenuOpen = false
                                            onDelete(server)
                                        },
                                    )
                                }
                            }
                            if (server.kind.isBrowsable()) {
                                Icon(
                                    Icons.Filled.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 6.dp),
                                )
                            }
                        }
                        if (index < servers.lastIndex) {
                            GlassDivider(startIndent = 66.dp)
                        }
                    }
                }
            }
        }

        item(key = "lan-discovery") {
            LanDiscoveryCard(
                scanning = scanning,
                discovered = discovered,
                savedServers = servers,
                onToggleScan = onToggleScan,
                onAdd = onAddDiscovered,
                onOpenExisting = onOpen,
            )
        }

        if (showLocalSources) {
            item(key = "local-sources") {
                LocalSourcesGroup(
                    onOpenLocalFile = onOpenLocalFile,
                    onAddLocalFolder = onAddLocalFolder,
                )
            }
        }
    }
}

@Composable
private fun LocalSourcesGroup(
    onOpenLocalFile: (() -> Unit)?,
    onAddLocalFolder: (() -> Unit)?,
) {
    val glass = LocalInkGlass.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.remote_section_local),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
        GlassGroupCard {
            if (onOpenLocalFile != null) {
                LocalSourceActionRow(
                    icon = Icons.Outlined.FileOpen,
                    tint = glass.accentIce,
                    title = stringResource(R.string.remote_open_local_file),
                    subtitle = stringResource(R.string.remote_open_local_file_desc),
                    onClick = onOpenLocalFile,
                )
            }
            if (onOpenLocalFile != null && onAddLocalFolder != null) {
                GlassDivider(startIndent = 66.dp)
            }
            if (onAddLocalFolder != null) {
                LocalSourceActionRow(
                    icon = Icons.Outlined.CreateNewFolder,
                    tint = glass.accentIce,
                    title = stringResource(R.string.remote_add_local_folder),
                    subtitle = stringResource(R.string.remote_add_local_folder_desc),
                    onClick = onAddLocalFolder,
                )
            }
        }
    }
}

@Composable
private fun LocalSourceActionRow(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 66.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassCircleBadge(icon = icon, tint = tint)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun serverIcon(kind: RemoteKind): ImageVector = when (kind) {
    RemoteKind.SMB -> Icons.Outlined.FolderShared
    RemoteKind.FTP, RemoteKind.WEBDAV -> Icons.Outlined.Cloud
    RemoteKind.OPDS, RemoteKind.KOMGA, RemoteKind.KAVITA -> Icons.Outlined.Dns
}

@Composable
private fun LanDiscoveryCard(
    scanning: Boolean,
    discovered: List<DiscoveredSmbServer>,
    savedServers: List<RemoteServer>,
    onToggleScan: () -> Unit,
    onAdd: (DiscoveredSmbServer) -> Unit,
    onOpenExisting: (String) -> Unit,
) {
    val glass = LocalInkGlass.current
    val actionLabel = stringResource(
        if (scanning) R.string.remote_discovery_stop else R.string.remote_discovery_scan,
    )

    GlassSurface(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassCircleBadge(icon = Icons.Outlined.Radar, tint = glass.accentIce)
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.remote_discovery_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onToggleScan,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .semantics { contentDescription = actionLabel },
                ) {
                    Text(actionLabel, color = glass.accentIce)
                }
            }

            if (scanning && discovered.isEmpty()) {
                Text(
                    text = stringResource(R.string.remote_discovery_scanning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!scanning && discovered.isEmpty()) {
                Text(
                    text = stringResource(R.string.remote_discovery_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val savedSmbByHost = remember(savedServers) {
                    savedServers.filterIsInstance<SmbServer>()
                        .associateBy { it.host.trim().lowercase(java.util.Locale.ROOT) }
                }
                discovered.forEach { host ->
                    val existing = savedSmbByHost[host.host.trim().lowercase(java.util.Locale.ROOT)]
                    val actionText = stringResource(
                        if (existing != null) R.string.remote_discovery_added else R.string.remote_discovery_add,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(InkRadius.Control))
                            .clickable {
                                if (existing != null) onOpenExisting(existing.id) else onAdd(host)
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AbsxSignalDot(
                            kind = if (existing != null) AbsxSignalKind.OFFLINE_READY else AbsxSignalKind.ONLINE,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = host.name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(R.string.remote_host_port, host.host, host.port),
                                style = MaterialTheme.typography.labelSmall.tabular(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = actionText,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (existing != null) glass.accentIce else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DeleteConfirmDialog(name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.remote_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.remote_cancel)) }
        },
        text = { Text(stringResource(R.string.remote_delete_confirm, name)) },
    )
}

@Composable
private fun serverLabel(server: RemoteServer): String {
    if (server.label.isNotBlank()) return server.label.trim()
    return when (server) {
        is SmbServer -> if (server.share.isNotBlank()) "${server.host}/${server.share}" else server.host
        is FtpServer -> server.host
        is WebDavServer -> server.baseUrl
        is OpdsServer -> server.baseUrl
        is KomgaServer -> server.baseUrl
        is KavitaServer -> server.baseUrl
    }
}

@Composable
@Suppress("CyclomaticComplexMethod")
private fun serverSubtitle(server: RemoteServer): String {
    val kind = when (server.kind) {
        RemoteKind.SMB -> stringResource(R.string.remote_kind_smb)
        RemoteKind.FTP -> stringResource(R.string.remote_kind_ftp)
        RemoteKind.WEBDAV -> stringResource(R.string.remote_kind_webdav)
        RemoteKind.OPDS -> stringResource(R.string.remote_kind_opds)
        RemoteKind.KOMGA -> stringResource(R.string.remote_kind_komga)
        RemoteKind.KAVITA -> stringResource(R.string.remote_kind_kavita)
    }
    if (server is SmbServer && server.isGuest) {
        return "$kind · ${stringResource(R.string.remote_server_status_guest)}"
    }
    val user = when (server) {
        is SmbServer -> server.username
        is FtpServer -> server.username
        is WebDavServer -> server.username
        is OpdsServer -> server.username
        is KomgaServer -> server.username
        is KavitaServer -> server.username
    }
    return if (user.isNullOrBlank()) kind else "$kind · $user"
}

private fun RemoteKind.isBrowsable(): Boolean =
    this == RemoteKind.SMB ||
        this == RemoteKind.FTP ||
        this == RemoteKind.WEBDAV ||
        this == RemoteKind.OPDS
