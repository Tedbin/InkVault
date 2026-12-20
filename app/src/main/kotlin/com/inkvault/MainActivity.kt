package com.inkvault

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.inkvault.core.data.settings.NightMode
import com.inkvault.core.ui.InkVaultTheme
import com.inkvault.core.ui.Motion
import com.inkvault.feature.library.BookCoverSource
import com.inkvault.feature.library.LibraryRoute
import com.inkvault.feature.library.LocalBookCovers
import com.inkvault.feature.library.OpenFileTypes
import com.inkvault.feature.reader.BookCovers
import com.inkvault.feature.reader.ReaderViewModel
import com.inkvault.feature.remote.REMOTE_LIST_ROUTE
import com.inkvault.feature.remote.browseRoute
import com.inkvault.feature.remote.remoteDestination
import com.inkvault.feature.settings.SETTINGS_ROUTE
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

/** Routes of the app graph. The reader carries its book's Uri, encoded, as its only argument. */
private const val LIBRARY_ROUTE = "library"
private const val READER_ROUTE = "reader/{uri}"

private fun readerRoute(uri: Uri) = "reader/${Uri.encode(uri.toString())}"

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
) {
    remoteDestination(
        onOpenForm = { id ->
            nav.navigate(if (id == null) "remote/form" else "remote/form?serverId=$id")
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
    var resume by remember { mutableStateOf<Uri?>(null) }
    var openBook by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }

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
        if (directUri == null) resume = vm.resumableBook()
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        if (folder != null) vm.addLocation(folder)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) openPickedFile(context, vm, picked, openOverLibrary)
    }

    Box(Modifier.fillMaxSize()) {
        AxisNavHost(nav, if (directUri != null) readerRoute(directUri) else LIBRARY_ROUTE) {
            composable(LIBRARY_ROUTE) {
                LaunchedEffect(Unit) { vm.rescanLocations() }
                LibraryRoute(
                    onOpenBook = { path -> openInOverlay(bookUri(path)) },
                    onAddLocation = { folderPicker.launch(null) },
                    onOpenFile = { picker.launch(OpenFileTypes.MIME_TYPES) },
                    onRescan = vm::rescanLocations,
                    onOpenSettings = { settingsOpen = true },
                    onOpenRemote = { nav.navigate(REMOTE_LIST_ROUTE) },
                    paused = bookCovers || settingsCovers,
                )
            }
            composable(READER_ROUTE) { entry ->
                val uri = entry.arguments?.getString("uri")?.let { raw ->
                    Uri.parse(if (raw.contains("://")) raw else Uri.decode(raw))
                }
                if (uri != null) {
                    val openFromReader: (Uri) -> Unit = { target ->
                        if (target.scheme == "inkvault-remote") {
                            nav.navigate("reader/${Uri.encode(target.toString())}") {
                                popUpTo(READER_ROUTE) { inclusive = true }
                            }
                        } else {
                            openOverLibrary(target)
                        }
                    }
                    ReaderDestination(
                        uri = uri,
                        readerVm = readerVm,
                        vm = vm,
                        open = openFromReader,
                        onSettings = { nav.navigate(SETTINGS_ROUTE) },
                    )
                }
            }
            settingsDestination(
                onOpenRemote = { nav.navigate(REMOTE_LIST_ROUTE) },
                onAddLocation = { folderPicker.launch(null) },
                onBack = { nav.popBackStack() },
            )
            remoteDestinations(nav, onOpenBook = openInOverlay)
        }

        // Unified reader sheet for both local books and SMB remote books (#25).
        OverlaySheet(
            value = openBook?.let(Uri::parse),
            onClose = { openBook = null },
            onGone = { bookCovers = false },
        ) { book, isExiting ->
            ReaderDestination(
                uri = book,
                readerVm = readerVm,
                vm = vm,
                open = openInOverlay,
                onSettings = { settingsOpen = true },
                isExiting = isExiting,
                onBack = { openBook = null },
            )
        }

        // Settings overlay sheet slides in from the end above both Library and Reader.
        OverlaySheet(
            value = if (settingsOpen) Unit else null,
            onClose = { settingsOpen = false },
            onGone = { settingsCovers = false },
            fromEnd = true,
        ) { _, _ ->
            SettingsScreen(
                onOpenRemote = {
                    settingsOpen = false
                    openBook = null
                    nav.navigate(REMOTE_LIST_ROUTE)
                },
                onAddLocation = { folderPicker.launch(null) },
                onBack = { settingsOpen = false },
            )
        }
    }

    ResumeEffect(resume, readerVm, vm, onOpen = { openBook = it }, onDone = { resume = null })
}

/** Opens [resume] over the library and, if it fails to open, forgets it and closes it again. */
@Composable
private fun ResumeEffect(
    resume: Uri?,
    readerVm: ReaderViewModel,
    vm: ShellViewModel,
    onOpen: (String?) -> Unit,
    onDone: () -> Unit,
) {
    LaunchedEffect(resume) {
        val target = resume ?: return@LaunchedEffect
        onOpen(target.toString())
        readerVm.ui.first { it.loading }
        val settled = readerVm.ui.first { !it.loading }
        if (settled.error != null) {
            vm.clearLastBook(target.toString())
            onOpen(null)
        }
        onDone()
    }
}

private fun sharedAxisIn(forward: Boolean): EnterTransition =
    slideInHorizontally(Motion.sharedAxisSlide()) { w ->
        (if (forward) w else -w) / Motion.SHARED_AXIS_FRACTION
    } + fadeIn(Motion.sharedAxisFadeIn())

private fun sharedAxisOut(forward: Boolean): ExitTransition =
    slideOutHorizontally(Motion.sharedAxisSlide()) { w ->
        (if (forward) -w else w) / Motion.SHARED_AXIS_FRACTION
    } + fadeOut(Motion.sharedAxisFadeOut())

private fun sharedAxisPopOut(): ExitTransition =
    sharedAxisOut(forward = false) + scaleOut(
        animationSpec = Motion.sharedAxisSlide(),
        targetScale = Motion.PREDICTIVE_BACK_SCALE,
    )

/**
 * NavHost with Material 3 Shared Axis X transitions and subtle 0.90x scale-down on popExit
 * for predictive back smoothness (issues #25, #27).
 */
@Composable
private fun AxisNavHost(nav: NavHostController, start: String, graph: NavGraphBuilder.() -> Unit) = NavHost(
    nav,
    startDestination = start,
    enterTransition = { sharedAxisIn(forward = true) },
    exitTransition = { sharedAxisOut(forward = true) },
    popEnterTransition = { sharedAxisIn(forward = false) },
    popExitTransition = { sharedAxisPopOut() },
    builder = graph,
)
