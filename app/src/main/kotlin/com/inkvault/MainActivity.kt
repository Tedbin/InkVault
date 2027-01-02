package com.inkvault

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.inkvault.core.data.settings.NightMode
import com.inkvault.core.ui.DockDestination
import com.inkvault.core.ui.FloatingGlassDock
import com.inkvault.core.ui.FloatingGlassDockClearance
import com.inkvault.core.ui.InkBackdrop
import com.inkvault.core.ui.InkVaultTheme
import com.inkvault.core.ui.Motion
import com.inkvault.feature.library.BookCoverSource
import com.inkvault.feature.library.HomeSection
import com.inkvault.feature.library.LibraryRoute
import com.inkvault.feature.library.LocalBookCovers
import com.inkvault.feature.library.OpenFileTypes
import com.inkvault.feature.reader.BookCovers
import com.inkvault.feature.reader.ReaderViewModel
import com.inkvault.feature.remote.REMOTE_LIST_ROUTE
import com.inkvault.feature.remote.ServerListScreen
import com.inkvault.feature.remote.browseRoute
import com.inkvault.feature.remote.remoteDestination
import com.inkvault.feature.remote.serverFormRoute
import com.inkvault.feature.settings.SettingsScreen
import com.inkvault.feature.settings.settingsDestination
import com.inkvault.remote.smb.SmbSessionPool
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val readerViewModel: ReaderViewModel by viewModels()
    private val shell: ShellViewModel by viewModels()

    /** Library cover art, provided down the tree so :feature:library never depends on the reader. */
    @Inject lateinit var covers: BookCovers

    private val trimCallback = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            readerViewModel.onTrimMemory(level)
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
        override fun onLowMemory() {
            readerViewModel.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The condition runs at first draw, after super.onCreate has injected the ViewModel.
        installSplashScreen().setKeepOnScreenCondition { shell.appPrefs.value == null }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        registerComponentCallbacks(trimCallback)
        // A Uri on the launch intent opens that book directly (VIEW from a file manager,
        // a device-storage location in §5.1, or an instrumented benchmark driving the reader).
        val direct = intent?.data
        // Start opening a launch Uri now rather than when the reader first composes. Composition
        // waits behind the splash (theme settings) and a first layout; on the reference phone that
        // was ~54 ms of the tap-to-first-page budget spent before the archive was even touched.
        if (direct != null) {
            readerViewModel.open(direct)
            // Every route that opens a book remembers it for §5.2 resume, not only the
            // single-document picker: a book opened by a file manager should resume too.
            shell.rememberBook(direct.toString())
        }
        setContent {
            val app = shell.appPrefs.collectAsStateWithLifecycle().value ?: return@setContent
            val dark = when (app.nightMode) {
                NightMode.ON -> true
                NightMode.OFF -> false
                NightMode.SYSTEM -> isSystemInDarkTheme()
            }
            LaunchedEffect(dark) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            InkVaultTheme(darkTheme = dark, dynamicColor = app.dynamicColour, trueBlack = app.trueBlack) {
                CompositionLocalProvider(LocalBookCovers provides BookCoverSource(covers::cover)) {
                    // The first-launch setup, once. Not for a book opened from another app: that
                    // launch is about the book, and the setup waits for the next ordinary start.
                    val setup = !app.onboarded && direct == null
                    Crossfade(setup, animationSpec = Motion.enter(), label = "setup") { isSetup ->
                        if (isSetup) Onboarding(onAddFolder = shell::addLocation) else Root(directUri = direct)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Issue #17: re-enable foreground SMB keepalive and cancel any pending idle release.
        SmbSessionPool.shared.onAppForeground()
    }

    override fun onStop() {
        // Issue #17: pause keepalive and allow idle SMB connections to release so NAS HDDs spin down.
        SmbSessionPool.shared.onAppBackground()
        super.onStop()
    }

    override fun onDestroy() {
        unregisterComponentCallbacks(trimCallback)
        super.onDestroy()
    }
}

/** Home route of the app graph; all books open in the unified OverlaySheet above it (#46). */
private const val LIBRARY_ROUTE = "library"

/** A library row's path: a document Uri as it stands, a device path as a file Uri. */
internal fun bookUri(path: String): Uri =
    if (path.contains("://")) Uri.parse(path) else Uri.fromFile(File(path))

/**
 * Remote servers list + add/edit form + folder browser (§5.5).
 * Issue #25: opening a remote book invokes [onOpenBook] which presents the same unified
 * [OverlaySheet] used for local books, preserving the Browse destination underneath and
 * ensuring identical predictive-back exit and system-bar restoration.
 */
private fun NavGraphBuilder.remoteDestinations(
    nav: NavHostController,
    onOpenBook: (Uri) -> Unit,
    paused: () -> Boolean,
) {
    remoteDestination(
        onOpenForm = { id ->
            nav.navigate(serverFormRoute(serverId = id))
        },
        onAddDiscovered = { discovered ->
            nav.navigate(serverFormRoute(host = discovered.host, label = discovered.name))
        },
        onFormDone = { nav.popBackStack() },
        onOpenBrowse = { serverId ->
            nav.navigate(browseRoute(serverId))
        },
        onOpenBook = { remoteUri ->
            onOpenBook(Uri.parse(remoteUri))
        },
        onBrowseBack = { nav.popBackStack() },
        onListBack = { nav.popBackStack() },
        paused = paused,
    )
}

/**
 * §5.2 auto-advance: looks up the next book off the main thread and, if there is one, replaces
 * this reader entry with it, so back from the next book returns to the library rather than to
 * the one just finished. Does nothing when there is none — auto-advance off, or nothing next.
 */
internal fun advanceFromReader(
    scope: CoroutineScope,
    vm: ShellViewModel,
    open: (Uri) -> Unit,
    bookId: String,
    inFlight: AtomicBoolean,
) {
    if (!inFlight.compareAndSet(false, true)) return
    scope.launch {
        try {
            vm.nextBook(bookId)?.let { next -> open(bookUri(next.path)) }
        } finally {
            inFlight.set(false)
        }
    }
}

/**
 * The app shell: the library is home, remote servers & browse are NavHost destinations, and both
 * the reader (local AND remote SMB, issue #25) and settings live in unified [OverlaySheet] layers
 * above the [AxisNavHost] so opening/closing a book never tears down the underlying screen.
 */
@Composable
private fun Root(directUri: Uri? = null, vm: ShellViewModel = hiltViewModel()) {
    val nav = rememberNavController()
    val context = androidx.compose.ui.platform.LocalContext.current
    val readerVm: ReaderViewModel = hiltViewModel(context as ComponentActivity)
    var openBook by rememberSaveable { mutableStateOf(directUri?.toString()) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var readerChromeOpen by remember { mutableStateOf(false) }
    val closeReader: () -> Unit = {
        readerChromeOpen = false
        openBook = null
        vm.clearLastBook()
    }

    // Covered until a sheet has fully left so the hidden Library grid does not recompose mid-exit.
    var bookCovers by remember { mutableStateOf(openBook != null) }
    var settingsCovers by remember { mutableStateOf(settingsOpen) }
    if (openBook != null) bookCovers = true
    if (settingsOpen) settingsCovers = true

    val openInOverlay: (Uri) -> Unit = { uri ->
        vm.rememberBook(uri.toString())
        openBook = uri.toString()
    }
    val openOverLibrary: (Uri) -> Unit = { uri ->
        vm.rememberBook(uri.toString())
        openBook = uri.toString()
        nav.popBackStack(LIBRARY_ROUTE, inclusive = false)
    }
    LaunchedEffect(Unit) {
        if (directUri == null) vm.clearLastBook()
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        if (folder != null) vm.addLocation(folder)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) openPickedFile(context, vm, picked, openOverLibrary)
    }

    var activeTab by rememberSaveable { mutableStateOf(AppTab.HOME) }
    BackHandler(enabled = activeTab != AppTab.HOME && openBook == null && !settingsOpen) {
        activeTab = AppTab.HOME
    }

    Box(Modifier.fillMaxSize()) {
        AxisNavHost(nav, LIBRARY_ROUTE) {
            composable(LIBRARY_ROUTE) {
                LaunchedEffect(Unit) { vm.rescanLocations() }
                HomeFourTabShell(
                    activeTab = activeTab,
                    onSelectTab = { activeTab = it },
                    paused = bookCovers || settingsCovers,
                    onOpenBook = { path -> openInOverlay(bookUri(path)) },
                    onAddLocation = { folderPicker.launch(null) },
                    onOpenFile = { picker.launch(OpenFileTypes.MIME_TYPES) },
                    onRescan = vm::rescanLocations,
                    onOpenRemoteFolder = { serverId, path -> nav.navigate(browseRoute(serverId, path)) },
                    onAddServer = { nav.navigate(serverFormRoute()) },
                    onAddDiscovered = { discovered ->
                        nav.navigate(serverFormRoute(host = discovered.host, label = discovered.name))
                    },
                    onEditServer = { id -> nav.navigate(serverFormRoute(serverId = id)) },
                    onOpenServer = { id -> nav.navigate(browseRoute(id)) },
                )
            }
            settingsDestination(
                onOpenRemote = { nav.navigate(REMOTE_LIST_ROUTE) },
                onAddLocation = { folderPicker.launch(null) },
                onBack = { nav.popBackStack() },
            )
            remoteDestinations(
                nav = nav,
                onOpenBook = openInOverlay,
                paused = { bookCovers || settingsCovers },
            )
        }

        // Unified reader sheet for both local books and SMB remote books (#25, #55, #56).
        // Close the book in onGone (after the slide-out completes) so the page stays visible
        // throughout exit instead of flashing "No readable pages" mid-transition.
        OverlaySheet(
            value = openBook?.let(Uri::parse),
            onClose = closeReader,
            onGone = {
                bookCovers = false
                readerVm.closeBook()
            },
            backEnabled = !readerChromeOpen,
        ) { book, isExiting ->
            ReaderDestination(
                uri = book,
                readerVm = readerVm,
                vm = vm,
                open = openInOverlay,
                onSettings = { settingsOpen = true },
                isExiting = isExiting,
                onBack = closeReader,
                onChromeVisibleChanged = { readerChromeOpen = it },
            )
        }

        // Settings overlay sheet uses the same unified enter/exit motion as Reader and NavHost.
        OverlaySheet(
            value = if (settingsOpen) Unit else null,
            onClose = { settingsOpen = false },
            onGone = { settingsCovers = false },
        ) { _, _ ->
            SettingsScreen(
                onOpenRemote = {
                    settingsOpen = false
                    closeReader()
                    nav.navigate(REMOTE_LIST_ROUTE)
                },
                onAddLocation = { folderPicker.launch(null) },
                onBack = { settingsOpen = false },
            )
        }
    }
}

private enum class AppTab { HOME, HISTORY, BROWSE, SETTINGS }

@Suppress("LongMethod", "LongParameterList")
@Composable
private fun HomeFourTabShell(
    activeTab: AppTab,
    onSelectTab: (AppTab) -> Unit,
    paused: Boolean,
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit,
    onAddServer: () -> Unit,
    onAddDiscovered: (com.inkvault.feature.remote.DiscoveredSmbServer) -> Unit,
    onEditServer: (String) -> Unit,
    onOpenServer: (String) -> Unit,
) {
    val browseTitle = stringResource(R.string.nav_browse)
    val dockItems = listOf(
        DockDestination(
            id = AppTab.HOME.name,
            label = stringResource(R.string.nav_home),
            icon = Icons.Outlined.AutoStories,
            selectedIcon = Icons.Filled.AutoStories,
        ),
        DockDestination(
            id = AppTab.HISTORY.name,
            label = stringResource(R.string.nav_history),
            icon = Icons.Outlined.History,
            selectedIcon = Icons.Filled.History,
        ),
        DockDestination(
            id = AppTab.BROWSE.name,
            label = browseTitle,
            icon = Icons.Outlined.FolderCopy,
            selectedIcon = Icons.Filled.FolderCopy,
        ),
        DockDestination(
            id = AppTab.SETTINGS.name,
            label = stringResource(R.string.nav_settings),
            icon = Icons.Outlined.Settings,
            selectedIcon = Icons.Filled.Settings,
        ),
    )
    InkBackdrop(Modifier.fillMaxSize()) {
        Crossfade(
            targetState = activeTab,
            animationSpec = Motion.tabCrossfade(),
            label = "homeTab",
            modifier = Modifier.fillMaxSize(),
        ) { tab ->
            when (tab) {
                AppTab.HOME -> {
                    LibraryRoute(
                        onOpenBook = onOpenBook,
                        onAddLocation = onAddLocation,
                        onOpenRemote = { onSelectTab(AppTab.BROWSE) },
                        onOpenRemoteFolder = onOpenRemoteFolder,
                        onOpenFile = onOpenFile,
                        onRescan = onRescan,
                        paused = paused,
                        externalSection = HomeSection.COMICS,
                        onExternalSectionChange = { next ->
                            if (next == HomeSection.RECENT) onSelectTab(AppTab.HISTORY)
                        },
                        showBottomBar = false,
                        bottomClearance = FloatingGlassDockClearance,
                    )
                }
                AppTab.HISTORY -> {
                    LibraryRoute(
                        onOpenBook = onOpenBook,
                        onAddLocation = onAddLocation,
                        onOpenRemote = { onSelectTab(AppTab.BROWSE) },
                        onOpenRemoteFolder = onOpenRemoteFolder,
                        onOpenFile = onOpenFile,
                        onRescan = onRescan,
                        paused = paused,
                        externalSection = HomeSection.RECENT,
                        onExternalSectionChange = { next ->
                            if (next == HomeSection.COMICS) onSelectTab(AppTab.HOME)
                        },
                        showBottomBar = false,
                        bottomClearance = FloatingGlassDockClearance,
                    )
                }
                AppTab.BROWSE -> {
                    ServerListScreen(
                        onAddServer = onAddServer,
                        onAddDiscovered = onAddDiscovered,
                        onEditServer = onEditServer,
                        onOpenServer = onOpenServer,
                        onBack = null,
                        headerTitle = browseTitle,
                        onOpenLocalFile = onOpenFile,
                        onAddLocalFolder = null,
                        onOpenSettings = null,
                        bottomClearance = FloatingGlassDockClearance,
                    )
                }
                AppTab.SETTINGS -> {
                    SettingsScreen(
                        onOpenRemote = { onSelectTab(AppTab.BROWSE) },
                        onAddLocation = onAddLocation,
                        onBack = null,
                        bottomClearance = FloatingGlassDockClearance,
                    )
                }
            }
        }
        FloatingGlassDock(
            items = dockItems,
            selectedId = activeTab.name,
            onSelect = { id -> AppTab.entries.firstOrNull { it.name == id }?.let(onSelectTab) },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/**
 * NavHost wired to the single app-wide [Motion] screen enter/exit transitions.
 */
@Composable
private fun AxisNavHost(nav: NavHostController, start: String, graph: NavGraphBuilder.() -> Unit) = NavHost(
    nav,
    startDestination = start,
    enterTransition = { Motion.screenEnter(forward = true) },
    exitTransition = { Motion.screenExit(forward = true) },
    popEnterTransition = { Motion.screenEnter(forward = false) },
    popExitTransition = { Motion.screenExit(forward = false) },
    predictivePopEnterTransition = { _ -> Motion.screenEnter(forward = false) },
    predictivePopExitTransition = { _ -> Motion.screenExit(forward = false) },
    builder = graph,
)
