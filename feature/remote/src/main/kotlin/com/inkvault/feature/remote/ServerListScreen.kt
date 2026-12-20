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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkvault.core.ui.AbsxShimmerPlaceholder
import com.inkvault.core.ui.AbsxSignalDot
import com.inkvault.core.ui.AbsxSignalKind
import com.inkvault.core.ui.Ink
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
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val canvasColor = if (isDark) Ink.Black else MaterialTheme.colorScheme.background
    val topBarColor = if (isDark) Ink.ScrimSolid else MaterialTheme.colorScheme.surface
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant

    Scaffold(
        containerColor = canvasColor,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = topBarColor,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                        actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                    title = { Text(stringResource(R.string.remote_title)) },
                    navigationIcon = {
                        if (onBack != null) {
                            IconButton(onClick = onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                            }
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = viewModel::refresh,
                            enabled = !refreshing,
                            modifier = Modifier.semantics { contentDescription = refreshLabel },
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null)
                        }
                    },
                )
                HorizontalDivider(thickness = 1.dp, color = hairlineColor)
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onAddServer,
                containerColor = if (isDark) Ink.PanelHigh else MaterialTheme.colorScheme.primary,
                contentColor = if (isDark) Ink.Paper else MaterialTheme.colorScheme.onPrimary,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.semantics { contentDescription = addLabel },
            ) {
                Icon(Icons.Filled.Add, contentDescription = null)
            }
        },
    ) { padding ->
        RefreshableContent(
            refreshing = refreshing,
            state = state,
            isDark = isDark,
            scanning = scanning,
            discovered = discovered,
            onToggleScan = { scanning = !scanning },
            onAddDiscovered = onAddDiscovered,
            onRefresh = viewModel::refresh,
            onRetry = viewModel::retry,
            onEditServer = onEditServer,
            onOpenServer = onOpenServer,
            onDelete = { pendingDelete = it },
            modifier = Modifier
                .background(canvasColor)
                .padding(padding),
        )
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

@Composable
private fun RefreshableContent(
    refreshing: Boolean,
    state: ServerListState,
    isDark: Boolean,
    scanning: Boolean,
    discovered: List<DiscoveredSmbServer>,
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
            ServerListState.Loading -> LoadingPane()
            ServerListState.Failed -> FailedPane(onRetry = onRetry)
            is ServerListState.Ready -> {
                ServerRows(
                    servers = state.servers,
                    isDark = isDark,
                    scanning = scanning,
                    discovered = discovered,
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
@Suppress("CyclomaticComplexMethod", "LongMethod")
private fun ServerRows(
    servers: List<RemoteServer>,
    isDark: Boolean,
    scanning: Boolean,
    discovered: List<DiscoveredSmbServer>,
    onToggleScan: () -> Unit,
    onAddDiscovered: (DiscoveredSmbServer) -> Unit,
    onEdit: (String) -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (RemoteServer) -> Unit,
) {
    val deleteLabel = stringResource(R.string.remote_delete)
    val editLabel = stringResource(R.string.remote_edit)
    val panelColor = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (servers.isEmpty()) {
            item(key = "empty") {
                Surface(
                    color = panelColor,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, hairlineColor),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.remote_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
        } else {
            items(servers, key = { it.id }) { server ->
                val label = serverLabel(server)
                val subtitle = serverSubtitle(server)
                val signal = when (server) {
                    is SmbServer -> if (server.isGuest) AbsxSignalKind.WARNING else AbsxSignalKind.ONLINE
                    is FtpServer -> if (server.useTls) AbsxSignalKind.ONLINE else AbsxSignalKind.WARNING
                    is WebDavServer, is OpdsServer -> AbsxSignalKind.ONLINE
                    is KomgaServer, is KavitaServer -> AbsxSignalKind.OFFLINE_READY
                }
                val open = {
                    if (server.kind.isBrowsable()) {
                        onOpen(server.id)
                    } else {
                        onEdit(server.id)
                    }
                }
                Surface(
                    color = panelColor,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, hairlineColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable(role = Role.Button) { open() },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                        IconButton(
                            onClick = { onEdit(server.id) },
                            modifier = Modifier.semantics { contentDescription = editLabel },
                        ) {
                            Icon(
                                Icons.Filled.Edit,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { onDelete(server) },
                            modifier = Modifier.semantics { contentDescription = deleteLabel },
                        ) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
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
                }
            }
        }

        item(key = "lan-discovery") {
            LanDiscoveryCard(
                isDark = isDark,
                scanning = scanning,
                discovered = discovered,
                savedServers = servers,
                onToggleScan = onToggleScan,
                onAdd = onAddDiscovered,
                onOpenExisting = onOpen,
            )
        }
    }
}

@Composable
private fun LanDiscoveryCard(
    isDark: Boolean,
    scanning: Boolean,
    discovered: List<DiscoveredSmbServer>,
    savedServers: List<RemoteServer>,
    onToggleScan: () -> Unit,
    onAdd: (DiscoveredSmbServer) -> Unit,
    onOpenExisting: (String) -> Unit,
) {
    val panelColor = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant
    val actionLabel = stringResource(
        if (scanning) R.string.remote_discovery_stop else R.string.remote_discovery_scan,
    )

    Surface(
        color = panelColor,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, hairlineColor),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Radar,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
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
                    Text(actionLabel)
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
                            color = if (existing != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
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
