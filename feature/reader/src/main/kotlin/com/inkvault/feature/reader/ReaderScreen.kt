@file:Suppress("TooManyFunctions")

package com.inkvault.feature.reader

import com.inkvault.core.data.BookPrefs
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.Motion
import androidx.compose.foundation.shape.ZeroCornerSize
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import com.inkvault.core.data.settings.RotationLock
import androidx.compose.runtime.DisposableEffect
import android.view.WindowManager
import android.content.pm.ActivityInfo
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.Flow
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.core.gpu.CropRect
import com.inkvault.core.gpu.ColourParams
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.focusable
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import android.app.Activity
import android.graphics.Bitmap
import android.os.Trace
import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.clipToBounds
import com.inkvault.model.PageLayout
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerScope
import androidx.compose.foundation.pager.PagerState
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.inkvault.model.TocEntry
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.inkvault.model.TapGrid
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalLifecycleOwner
import com.inkvault.core.decode.PageImage
import com.inkvault.model.FitContext
import com.inkvault.model.FitMode
import com.inkvault.core.data.settings.fitFor
import com.inkvault.core.data.settings.overriddenBy
import androidx.compose.ui.platform.LocalConfiguration
import com.inkvault.model.ReadingFlow
import com.inkvault.model.Spreads
import com.inkvault.model.TapZone
import com.inkvault.model.column
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
fun ReaderScreen(
    uri: Uri,
    modifier: Modifier = Modifier,
    /** Opens the settings destination; null where the host has none (previews, tests). */
    onSettings: (() -> Unit)? = null,
    /**
     * Turning forward past the last screen (§5.2 auto-advance); null where the host has nowhere
     * to send it (previews, tests). Fires once per attempt, never on every frame — see [Pages]
     * and [Strip].
     */
    onFinished: (() -> Unit)? = null,
    onPrevBook: (() -> Unit)? = null,
    onNextBook: (() -> Unit)? = null,
    /** Optional callback triggered by the auth-expired remote error card ("Sign in again"). */
    onRemoteReauth: (() -> Unit)? = null,
    /** Set true when exit animation starts so system bars restore immediately without flash (#25). */
    isExiting: Boolean = false,
    /** Optional back handler override for unified overlay/navigation exit (#25). */
    onBack: (() -> Unit)? = null,
    /** Reports whether the reader HUD chrome is currently visible so outer Back defers (#56). */
    onChromeVisibleChanged: ((Boolean) -> Unit)? = null,
    vm: ReaderViewModel = hiltViewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val reopenSnapshot by vm.reopenSnapshot.collectAsStateWithLifecycle()
    val global by vm.readerPrefs.collectAsStateWithLifecycle()
    val rendering by vm.renderingPrefs.collectAsStateWithLifecycle()
    // A book's own choices win over the global ones (§5.2), and only for this book.
    val options: ReaderOptionsViewModel = hiltViewModel()
    val book by remember(ui.bookId) { options.bookPrefs(ui.bookId) }.collectAsStateWithLifecycle(null)
    val prefs = readingPrefsFor(global, book, ui.isPdf)
    // Hoisted above the Pages/Strip split so choosing the continuous-vertical layout from the
    // open chrome does not close it: Pages and Strip are different call sites, and a `remember`
    // owned by either one is torn down the moment the `when` below takes the other branch.
    // rememberSaveable also survives a config change this activity does not declare (font scale,
    // locale, keyboard) — MainActivity would otherwise have to declare every such change instead.
    val chromeState = rememberSaveable { mutableStateOf(false) }
    // Auto background (§4, §5.2, milestone 5): hoisted like chromeState above — Pages and Strip
    // are different call sites, and state owned by either one would be torn down the moment the
    // other is composed instead. One colour per settled page (PageCanvas reports one per page it
    // loads); backgroundPage names which of those is live right now. TODO(lead) from #26 done here.
    val pageBackgrounds = remember { mutableStateMapOf<Int, Color>() }
    val backgroundPage = remember { mutableStateOf(0) }
    val isDarkReaderSurface = LocalInkGlass.current.isDark || prefs.darkPages
    val defaultReaderBackground = if (isDarkReaderSurface) Color.Black else Color.White
    val targetBackground = readerBackgroundFor(
        autoBackground = rendering.autoBackground,
        pageBackgrounds = pageBackgrounds,
        settledPage = backgroundPage.value,
        defaultBackground = defaultReaderBackground,
    )
    val animatedBackground by animateColorAsState(targetBackground, label = "readerBackground")
    val readerErrorInk = if (isDarkReaderSurface) Color.White else MaterialTheme.colorScheme.onBackground

    val readerActivity = LocalView.current.context as? Activity
    DisposableEffect(readerActivity) {
        onDispose {
            readerActivity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(uri) { vm.open(uri) }
    LaunchedEffect(chromeState.value) { onChromeVisibleChanged?.invoke(chromeState.value) }
    DisposableEffect(Unit) { onDispose { onChromeVisibleChanged?.invoke(false) } }
    // Allow immediate non-blocking Back exit while a slow remote PDF is still loading or errored (#56).
    ReaderLoadBackHandler(onBack = onBack, ui = ui, onClose = vm::closeBook)

    Box(
        modifier
            .fillMaxSize()
            // The reading surface is not a Material surface, it is the page (§7). Auto background
            // crossfades this to the settled page's own edge colour; off (or before a first
            // report) it is exactly today's flat black.
            .background(animatedBackground),
        contentAlignment = Alignment.Center,
    ) {
        when {
            ui.loading -> {
                val snap = reopenSnapshot?.bitmap?.takeUnless { it.isRecycled }
                val isStrip = prefs.pageLayout == PageLayout.CONTINUOUS_VERTICAL
                if (snap != null) {
                    Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = if (isStrip) Alignment.TopCenter else Alignment.Center,
                    ) {
                        Image(
                            bitmap = snap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = if (isStrip) ContentScale.FillWidth else ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().darkPages(prefs.darkPages),
                        )
                    }
                } else {
                    CircularProgressIndicator()
                }
            }
            ui.textEpub -> TextEpubReader(uri, ui.title, onSettings)
            // Generic string from the ViewModel — never a raw Uri or entry name.
            ui.error != null && ui.remoteErrorKind != null -> RemoteReaderErrorView(
                kind = ui.remoteErrorKind!!,
                onRetry = { vm.open(uri) },
                onReauth = onRemoteReauth,
            )
            ui.error != null -> Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(ui.error!!, color = readerErrorInk)
                Button(onClick = { vm.open(uri) }) {
                    Text(stringResource(R.string.reader_retry))
                }
            }
            ui.pageCount == 0 -> Text(
                stringResource(R.string.reader_no_pages),
                color = readerErrorInk,
            )
            prefs.pageLayout == PageLayout.CONTINUOUS_VERTICAL ->
                Strip(
                    ui.pageCount, vm.readingPage, ui.bookId, ui.title, prefs, vm, onSettings, onFinished,
                    onPrevBook, onNextBook, chromeState, pageBackgrounds, backgroundPage, rendering.enhanceEnabled,
                    isExiting, onBack, ui.isPdf, { vm.addCurrentToLibrary(uri) },
                )
            else ->
                Pages(
                    ui.pageCount, vm.readingPage, ui.bookId, ui.title, prefs, vm, onSettings, onFinished,
                    onPrevBook, onNextBook, chromeState, pageBackgrounds, backgroundPage, rendering.enhanceEnabled,
                    isExiting, onBack, ui.isPdf, { vm.addCurrentToLibrary(uri) },
                )
        }
        // Visible on open, also in the empty recovery case. Chrome has its own top bar; do not
        // cover its controls. The report never participates in page counts or seeking.
        if (!chromeState.value || ui.pageCount == 0) {
            ui.recoveryNotice?.let { notice ->
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = CHROME_ALPHA),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding(),
                ) {
                    Text(notice, modifier = Modifier.padding(16.dp))
                }
            }
        }
        // The prompt overlays every state, including the generic failure it rides on.
        PasswordPrompt(ui.passwordRequired, ui.passwordIncorrect, { vm.open(uri, it) }, vm::cancelPasswordPrompt)
    }
}

/**
 * The letterbox's target colour right now (§4, §5.2, milestone 5): the settled page's own
 * sampled colour when auto background is on and that page has reported one; opaque black
 * otherwise — off, or before any page has settled — which is exactly today's flat background.
 * Pure and total, so the one-colour-per-settled-page rule is unit-tested on the JVM, with no
 * page geometry, animation or instrumentation harness involved.
 */
internal fun readerBackgroundFor(
    autoBackground: Boolean,
    pageBackgrounds: Map<Int, Color>,
    settledPage: Int,
    defaultBackground: Color = Color.Black,
): Color = if (autoBackground) pageBackgrounds[settledPage] ?: defaultBackground else defaultBackground

internal const val CHROME_ALPHA = 0.97f

/** The most of the screen the chrome may take, so a page is always partly visible behind it. */
internal const val CHROME_MAX_HEIGHT = 0.7f

/** One + or − press scales by a quarter; eight presses cross the whole zoom range. */
private const val KEY_ZOOM_STEP = 1.25f
private const val ZOOM_STEP_BUFFER = 4

private const val HALF = 0.5f

/** Shared with [pagerStep] and [stripStep] in ReaderAdvance.kt. */
internal const val PERCENT = 100f

@Composable
private fun Pages(
    pageCount: Int,
    startPage: Int,
    bookId: String,
    title: String,
    prefs: ReaderPrefs,
    vm: ReaderViewModel,
    onSettings: (() -> Unit)?,
    onFinished: (() -> Unit)?,
    onPrevBook: (() -> Unit)?,
    onNextBook: (() -> Unit)?,
    chromeState: MutableState<Boolean>,
    /** One sampled background colour per page loaded so far (§4, §5.2, milestone 5). */
    pageBackgrounds: MutableMap<Int, Color>,
    /** Which page's colour the letterbox is crossfading toward. */
    backgroundPage: MutableState<Int>,
    enhanceEnabled: Boolean,
    isExiting: Boolean,
    onBack: (() -> Unit)?,
    isPdf: Boolean = false,
    onAddToLibrary: (() -> Unit)? = null,
) {
    val flow = prefs.readingFlow
    // The pager counts screens; everything else (progress, seeking, keys) speaks book pages.
    val layout = prefs.pageLayout.forScreen(
        landscape = LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE,
        autoDualInLandscape = prefs.autoDualPageInLandscape,
    )
    val spreads = remember(pageCount, layout, prefs.spreadShiftOffset) {
        Spreads.of(pageCount, layout, shiftOffset = prefs.spreadShiftOffset)
    }
    val pagerState = rememberPagerState(initialPage = Spreads.indexOf(spreads, startPage)) { spreads.size }
    // A layout change regroups the pages: land on the page being read, not on whatever spread
    // happens to sit at the old index. Rebuilding the whole reader instead would also throw away
    // the open chrome, which is where the layout was just chosen.
    LaunchedEffect(spreads) { pagerState.scrollToPage(Spreads.indexOf(spreads, vm.readingPage)) }
    // Per page, not one flag: page N's zoom or overflow must not lock the pager on page N+1.
    val locks = remember(pageCount) { mutableStateMapOf<Int, Boolean>() }
    val scope = rememberCoroutineScope()
    // Edge swipes arrive in screen terms; in a mirrored right-to-left book left brings the previous
    // page. See pagerStep (ReaderAdvance.kt) for the last-screen / onFinished behaviour.
    val goTo: (Int) -> Unit = pagerStep(pagerState, spreads.lastIndex, prefs, scope, onFinished)
    val turn: (Boolean) -> Unit = { forward -> goTo(if (forward != (flow == ReadingFlow.RTL)) 1 else -1) }
    var chrome by chromeState
    val tap: (TapZone) -> Unit = { zone -> onTapZone(zone, goTo, prefs.tapZonePreset) { chrome = !chrome } }
    var longPressedPage by remember { mutableStateOf<Int?>(null) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var activeHitIndex by remember { mutableIntStateOf(0) }
    var sharedZoomScale by remember(bookId) { mutableFloatStateOf(1f) }
    val lightReaderSurface = !(LocalInkGlass.current.isDark || prefs.darkPages)
    ReaderWindow(prefs, immersive = !chrome && !isExiting, lightSurface = lightReaderSurface)

    // §5.3: keyboard and gamepad alone must be enough. Zoom goes only to the page being looked at.
    val zoomSteps = remember { MutableSharedFlow<Float>(extraBufferCapacity = ZOOM_STEP_BUFFER) }
    val jump: (Int) -> Unit = { to -> scope.launch { pagerState.scrollToPage(Spreads.indexOf(spreads, to)) } }
    val rtl = flow == ReadingFlow.RTL
    val vertical = flow == ReadingFlow.VERTICAL
    val keys = readerKeys(
        rtl, prefs.volumeKeysTurnPages, goTo, jump, pageCount - 1, zoomSteps::tryEmit,
    ) { chrome = !chrome }

    // Persist progress as the reader moves. snapshotFlow keeps this off the composition path.
    // Keyed on pagerState, not spreads: it must keep running, unbroken, across a page-layout
    // change (spreads is recreated, but the pager itself is not). rememberUpdatedState is what
    // makes that safe — without it this coroutine would go on closing over the FIRST spreads it
    // ever saw, indexing settledPage into an array sized for a different layout: out of bounds
    // (a crash) if the new grouping is finer, or a wrong page silently written to progress if
    // it is coarser.
    val currentSpreads by rememberUpdatedState(spreads)
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { settled ->
            // A settled index that outran a just-shrunk spreads list is stale, not a page: skip
            // it rather than write the wrong page to progress. The re-targeting effect follows.
            currentSpreads.getOrNull(settled)?.let { vm.settlePage(it.first, backgroundPage) }
        }
    }

    // §3's "tap book -> first page rendered" ends here, not at the first frame: the window is up
    // long before the page is decoded. ReportDrawnWhen turns that into timeToFullDisplayMs.
    var firstPageDrawn by remember(bookId) { mutableStateOf(false) }
    ReportDrawnWhen { firstPageDrawn }
    val toc by vm.toc.collectAsStateWithLifecycle()
    var landscapePage by remember(bookId) { mutableStateOf(false) }
    val fitContext = rememberFitContext(landscapePage)

    // A page is laid out the same way whichever pager hosts it; only the axis and direction change.
    val page: @Composable PagerScope.(Int) -> Unit = { screen ->
        val spread = spreads[screen]
        val current = screen == pagerState.currentPage
        val offscreen = screen != pagerState.settledPage && !pagerState.isScrollInProgress
        SpreadRow(spread, rtl, Modifier.transition(pagerState, screen, prefs.transition, vertical)) { index, side ->
            PageSlot(
                index = index, bookId = bookId, vm = vm, fitMode = null, prefs = prefs, rightToLeft = rtl,
                pagerVertical = vertical,
                onLoaded = { if (current) landscapePage = it.width > it.height },
                onBaseReady = { if (current && index == spread.first) firstPageDrawn = true },
                // Neighbours wait for the page on screen: decoded together, it finished last (see PageSlot).
                decodeNow = current || firstPageDrawn,
                onPagerLockChanged = { locks[index] = it },
                onEdgeSwipe = turn, onTapZone = tap, spreadSide = side,
                zoomSteps = if (current) zoomSteps else null,
                onBackgroundColour = { pageBackgrounds[index] = it },
                onLongPressPage = { longPressedPage = it },
                lockedScale = if (prefs.lockZoomAcrossPages) sharedZoomScale else null,
                onScaleSettled = if (prefs.lockZoomAcrossPages) { s -> sharedZoomScale = s } else null,
                isOffscreen = offscreen,
            )
        }
    }
    // Isolate integer page index from fractional pager scroll offset so Pages does not recompose every frame (#56).
    val currentPageIndex by remember(pagerState) { derivedStateOf { pagerState.currentPage } }
    // A zoomed or overflowing page owns its drags and turns itself at the edge (see PageCanvas).
    val scrollable = Spreads.at(spreads, currentPageIndex).none { locks[it] == true }
    Box(Modifier.fillMaxSize().then(keys)) {
        ReaderPager(flow, pagerState, scrollable, page)
        val activeSpread = Spreads.at(spreads, currentPageIndex)
        ReaderChrome(
            visible = chrome, page = activeSpread.first, pageCount = pageCount,
            title = title, onSettings = onSettings, onSeek = jump, onDismiss = { chrome = false },
            bookId = bookId, strip = vm::thumbnail.takeIf { prefs.thumbnailStrip }, toc = toc,
            onExport = { vm.exportPage(activeSpread.first) },
            fitFor = fitContext, prefs = prefs, enhanceEnabled = enhanceEnabled,
            onPrevBook = onPrevBook, onNextBook = onNextBook, onBack = onBack, isPdf = isPdf,
            currentSpread = activeSpread,
            onAddToLibrary = onAddToLibrary,
            longPressedPage = longPressedPage,
            onDismissLongPress = { longPressedPage = null },
            onExportPage = vm::exportPage,
            onSetPageAsCover = vm::setPageAsCover,
        )
    }
}

/**
 * Continuous vertical reading (§5.2): every page fit to width in one scrolling column, for webtoons
 * and strips whose "pages" are cut wherever the scanner felt like it.
 *
 * Each page's height is unknown until its header is read, so it holds a screen until then; the
 * ratio is remembered for the book, so scrolling back never resizes what is above the reader.
 * Keys and edge taps move by most of a screen, not by an item: one item can be many screens tall.
 */
@Composable
@Suppress("LongMethod")
private fun Strip(
    pageCount: Int,
    startPage: Int,
    bookId: String,
    title: String,
    prefs: ReaderPrefs,
    vm: ReaderViewModel,
    onSettings: (() -> Unit)?,
    onFinished: (() -> Unit)?,
    onPrevBook: (() -> Unit)?,
    onNextBook: (() -> Unit)?,
    chromeState: MutableState<Boolean>,
    /** One sampled background colour per page loaded so far (§4, §5.2, milestone 5). */
    pageBackgrounds: MutableMap<Int, Color>,
    /** Which page's colour the letterbox is crossfading toward. */
    backgroundPage: MutableState<Int>,
    enhanceEnabled: Boolean,
    isExiting: Boolean,
    onBack: (() -> Unit)?,
    isPdf: Boolean = false,
    onAddToLibrary: (() -> Unit)? = null,
) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = startPage)
    val scope = rememberCoroutineScope()
    var chrome by chromeState
    val lightReaderSurface = !(LocalInkGlass.current.isDark || prefs.darkPages)
    ReaderWindow(prefs, immersive = !chrome && !isExiting, lightSurface = lightReaderSurface)
    // See stripStep (ReaderAdvance.kt) for the can't-scroll-further / onFinished behaviour.
    val step: (Int) -> Unit = stripStep(listState, prefs, scope, onFinished)
    val jump: (Int) -> Unit = { to -> scope.launch { listState.scrollToItem(to.coerceIn(0, pageCount - 1)) } }
    val tap: (TapZone) -> Unit = { zone -> onTapZone(zone, step, prefs.tapZonePreset) { chrome = !chrome } }
    var longPressedPage by remember { mutableStateOf<Int?>(null) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var activeHitIndex by remember { mutableIntStateOf(0) }
    var sharedZoomScale by remember(bookId) { mutableFloatStateOf(1f) }
    val rtl = prefs.readingFlow == ReadingFlow.RTL
    // ponytail: no keyboard zoom in a strip; pinch zooms a page in place. Add when a strip has a focus page.
    val keys = readerKeys(rtl, prefs.volumeKeysTurnPages, step, jump, pageCount - 1, { false }) { chrome = !chrome }
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { vm.settlePage(it, backgroundPage) }
    }
    var firstPageDrawn by remember(bookId) { mutableStateOf(false) }
    ReportDrawnWhen { firstPageDrawn }
    val toc by vm.toc.collectAsStateWithLifecycle()
    val aspects = remember(bookId) { StripAspects() }
    val zoom = remember(listState) { StripZoomState(listState) }
    val stripPage = rememberStripPage(zoom, scope) { x, y, w, h -> tap(TapGrid.zoneAt(x, y, w, h, rtl)) }

    Box(Modifier.fillMaxSize().then(keys)) {
        Box(
            Modifier.fillMaxSize().clipToBounds()
                .onGloballyPositioned { stripPage.placed[0] = it }
                .stripZoomGestures(zoom),
        ) {
        // Shorter than the screen (a one-page PDF), it sits in the middle; a longer strip is unchanged.
        LazyColumn(Modifier.stripZoomLayout(zoom).fillMaxSize(), listState, verticalArrangement = Arrangement.Center) {
            items(pageCount) { index ->
                val aspect = aspects[index]
                val size = aspect?.let { Modifier.fillMaxWidth().aspectRatio(it) } ?: Modifier.fillParentMaxSize()
                Box(size.clipToBounds()) {
                    PageSlot(
                        index = index, bookId = bookId, vm = vm, fitMode = FitMode.FIT_WIDTH, prefs = prefs,
                        rightToLeft = rtl,
                        pagerVertical = true, onPagerLockChanged = {}, onEdgeSwipe = {}, onTapZone = tap,
                        spreadSide = SpreadSide.NONE, onBaseReady = { if (index == startPage) firstPageDrawn = true },
                        decodeNow = true, zoomSteps = null,
                        onLoaded = { aspects.loaded(index, it.width, it.height) },
                        onSnapshotAspect = { w, h -> aspects.seedFromSnapshot(index, w, h) },
                        onCropDecided = { crop -> aspects.cropped(index, crop) },
                        onBackgroundColour = { pageBackgrounds[index] = it },
                        strip = stripPage,
                        onLongPressPage = { longPressedPage = it },
                                lockedScale = if (prefs.lockZoomAcrossPages) sharedZoomScale else null,
                                onScaleSettled = if (prefs.lockZoomAcrossPages) { s -> sharedZoomScale = s } else null,
                    )
                }
            }
        }
        }
        ReaderChrome(
            visible = chrome, page = listState.firstVisibleItemIndex, pageCount = pageCount,
            title = title, onSettings = onSettings, onSeek = jump, onDismiss = { chrome = false },
            bookId = bookId, strip = vm::thumbnail.takeIf { prefs.thumbnailStrip }, toc = toc,
            onExport = { vm.exportPage(listState.firstVisibleItemIndex) },
            fitFor = null, prefs = prefs, enhanceEnabled = enhanceEnabled,
            onPrevBook = onPrevBook, onNextBook = onNextBook, onBack = onBack, isPdf = isPdf,
            onAddToLibrary = onAddToLibrary,
            longPressedPage = longPressedPage,
            onDismissLongPress = { longPressedPage = null },
            onExportPage = vm::exportPage,
            onSetPageAsCover = vm::setPageAsCover,
        )
    }
}

/**
 * Focus plus key handling for the reader surface. Focus is requested on entry: without it no key
 * reaches the reader and a keyboard or gamepad user cannot even start. Key-down only, so a held key
 * repeats through the system's own key repeat rather than firing twice per press.
 */
@Composable
@Suppress("LongParameterList")
private fun readerKeys(
    rightToLeft: Boolean,
    volumeKeys: Boolean,
    onStep: (Int) -> Unit,
    onJump: (Int) -> Unit,
    lastPage: Int,
    onZoom: (Float) -> Boolean,
    onToggleChrome: () -> Unit,
): Modifier {
    val focus = remember { FocusRequester() }
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val dispatch by rememberUpdatedState { action: ReaderKeyAction ->
        when (action) {
            ReaderKeyAction.NEXT_PAGE -> onStep(1)
            ReaderKeyAction.PREVIOUS_PAGE -> onStep(-1)
            ReaderKeyAction.FIRST_PAGE -> onJump(0)
            ReaderKeyAction.LAST_PAGE -> onJump(lastPage)
            ReaderKeyAction.ZOOM_IN -> onZoom(KEY_ZOOM_STEP)
            ReaderKeyAction.ZOOM_OUT -> onZoom(1f / KEY_ZOOM_STEP)
            ReaderKeyAction.TOGGLE_CHROME -> onToggleChrome()
            ReaderKeyAction.BACK -> back?.onBackPressed()
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    return Modifier
        .focusRequester(focus)
        .focusable()
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val action = ReaderKeys.actionFor(
                event.nativeKeyEvent.keyCode, event.isShiftPressed, rightToLeft, volumeKeys,
            ) ?: return@onPreviewKeyEvent false
            dispatch(action)
            true
        }
}

/**
 * One screen of the pager: a page alone, or two facing pages, each in its half. Placed by absolute
 * left and right, not start and end: the book's flow decides which page is on the left, never the
 * phone's language.
 */
@Composable
private fun SpreadRow(
    spread: IntRange,
    rightToLeft: Boolean,
    modifier: Modifier = Modifier,
    slot: @Composable (index: Int, side: SpreadSide) -> Unit,
) {
    if (spread.first == spread.last) {
        // Clipped: a zoomed Canvas draws outside its own bounds and would otherwise spill over
        // adjacent pager pages during and after a page turn.
        Box(modifier.fillMaxSize().clipToBounds()) { slot(spread.first, SpreadSide.NONE) }
        return
    }
    val (left, right) = if (rightToLeft) spread.last to spread.first else spread.first to spread.last
    Box(modifier.fillMaxSize()) {
        // Clipped: a canvas draws outside its bounds, and a zoomed page would cover its neighbour.
        Box(Modifier.fillMaxWidth(HALF).fillMaxHeight().align(AbsoluteAlignment.CenterLeft).clipToBounds()) {
            slot(left, SpreadSide.LEFT)
        }
        Box(Modifier.fillMaxWidth(HALF).fillMaxHeight().align(AbsoluteAlignment.CenterRight).clipToBounds()) {
            slot(right, SpreadSide.RIGHT)
        }
    }
}


/**
 * The window behaviour §5.2 makes settings: keep the screen on, lock rotation, draw under the
 * cutout. Applied while the reader is on screen and put back when it leaves, so the rest of the app
 * never inherits a locked orientation or a screen that will not sleep.
 */
@Composable
private fun ReaderWindow(prefs: ReaderPrefs, immersive: Boolean, lightSurface: Boolean = false) {
    ImmersiveWhile(hidden = immersive, lightSurface = lightSurface)
    val view = LocalView.current
    val activity = view.context as? Activity
    DisposableEffect(prefs.keepScreenOn) {
        view.keepScreenOn = prefs.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(prefs.rotationLock, activity) {
        activity?.requestedOrientation = rotationLockToOrientation(prefs.rotationLock)
    }
    DisposableEffect(prefs.useCutout, activity) {
        val window = activity?.window
        val previous = window?.attributes?.layoutInDisplayCutoutMode
        window?.attributes = window?.attributes?.apply {
            layoutInDisplayCutoutMode = if (prefs.useCutout) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
        onDispose {
            if (window != null && previous != null) {
                window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = previous }
            }
        }
    }
}

/**
 * Immersive reading: the system bars are hidden while the chrome is, and a swipe from an edge
 * brings them back transiently without disturbing the page.
 *
 * The bars come back the moment the reader leaves composition. They did not before: the library
 * opened with no status bar, the bars returned a beat later and the whole screen jumped down
 * mid-transition — the back animation looked broken when it was the insets that moved.
 */
@Composable
private fun ImmersiveWhile(hidden: Boolean, lightSurface: Boolean) {
    val view = LocalView.current
    val window = (view.context as? Activity)?.window
    val appLightBars = !LocalInkGlass.current.isDark
    DisposableEffect(hidden, window, lightSurface, appLightBars) {
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.isAppearanceLightStatusBars = lightSurface
        controller?.isAppearanceLightNavigationBars = lightSurface
        if (hidden) controller?.hide(WindowInsetsCompat.Type.systemBars())
        else controller?.show(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.isAppearanceLightStatusBars = appLightBars
            controller?.isAppearanceLightNavigationBars = appLightBars
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun PageSlot(
    index: Int,
    bookId: String,
    vm: ReaderViewModel,
    /** Forces one fit, for a layout that has no choice: a continuous strip is fit to width. */
    fitMode: FitMode?,
    prefs: ReaderPrefs,
    rightToLeft: Boolean,
    pagerVertical: Boolean,
    onPagerLockChanged: (Boolean) -> Unit,
    onEdgeSwipe: (Boolean) -> Unit,
    onTapZone: (TapZone) -> Unit,
    spreadSide: SpreadSide,
    onBaseReady: () -> Unit,
    /**
     * False until this page may start decoding. beyondViewportPageCount composes both neighbours
     * immediately, and on the reference phone their decodes ran alongside the current page's: three
     * 6 MP JPEGs at once, and the one the reader was waiting for came last (295 ms against 179, 185).
     */
    decodeNow: Boolean,
    zoomSteps: Flow<Float>?,
    /** The page's header is read: its dimensions are known. Only valid (non-empty) pages. */
    onLoaded: (PageImage) -> Unit = {},
    /** Fires as soon as a disk reopen snapshot is available, so a strip lays out full-width on frame 0. */
    onSnapshotAspect: ((Int, Int) -> Unit)? = null,
    /** Fires once when the page's border crop is decided (or null if uncropped / crop disabled). */
    onCropDecided: ((CropRect?) -> Unit)? = null,
    /** Fires once per load with this page's sampled edge colour (§4, §5.2, milestone 5). */
    onBackgroundColour: (Color) -> Unit = {},
    /** Set in a continuous strip, which zooms as a whole: see [StripPage]. */
    strip: StripPage? = null,
    onLongPressPage: ((Int) -> Unit)? = null,
    lockedScale: Float? = null,
    onScaleSettled: ((Float) -> Unit)? = null,
    isOffscreen: Boolean = false,
) {
    var image by remember(index) { mutableStateOf<PageImage?>(null) }
    var attempts by remember(index) { mutableIntStateOf(0) }
    var loading by remember(index) { mutableStateOf(true) }
    var baseLanded by remember(bookId, index) { mutableStateOf(false) }
    var snapshot by remember(bookId, index) {
        mutableStateOf(
            vm.reopenSnapshot.value
                ?.takeIf { it.bookId == bookId && it.pageIndex == index }
                ?.bitmap,
        )
    }
    LaunchedEffect(snapshot) {
        val snap = snapshot?.takeUnless { it.isRecycled } ?: return@LaunchedEffect
        onSnapshotAspect?.invoke(snap.width, snap.height)
    }
    LaunchedEffect(bookId, index) {
        if (snapshot == null && !baseLanded && bookId.isNotEmpty()) {
            val loaded = vm.loadSnapshot(bookId, index)
            if (!baseLanded) snapshot = loaded
        }
    }
    LaunchedEffect(index, attempts, decodeNow) {
        if (!decodeNow) return@LaunchedEffect
        loading = true
        Trace.beginAsyncSection("absx.pageImage p=$index", index)
        image = vm.pageImage(index)
        image?.takeIf { it.width > 0 && it.height > 0 }?.let(onLoaded)
        Trace.endAsyncSection("absx.pageImage p=$index", index)
        loading = false
    }
    val img = image?.takeIf { it.width > 0 && it.height > 0 }
    val screen = LocalConfiguration.current
    val fit = fitMode ?: img?.let {
        prefs.fitFor(FitContext.of(screen.screenWidthDp, screen.screenHeightDp, it.width, it.height))
    } ?: prefs.fitMode
    PageSlotContent(
        img = img, loading = loading, fit = fit, bookId = bookId, index = index,
        vm = vm, rightToLeft = rightToLeft, pagerVertical = pagerVertical,
        onPagerLockChanged = onPagerLockChanged, onEdgeSwipe = onEdgeSwipe, onTapZone = onTapZone,
        spreadSide = spreadSide,
        onBaseReady = {
            baseLanded = true
            snapshot = null
            vm.clearReopenSnapshot()
            onBaseReady()
        },
        zoomSteps = zoomSteps,
        onCropDecided = onCropDecided, onBackgroundColour = onBackgroundColour,
        onInvalidate = { vm.invalidatePage(index); attempts++ }, dark = prefs.darkPages, strip = strip,
        onLongPressPage = onLongPressPage,
        lockedScale = lockedScale,
        onScaleSettled = onScaleSettled,
        snapshot = if (baseLanded) null else snapshot,
        isOffscreen = isOffscreen,
    )
}

/**
 * The three-way content switch for one reader page — decoded surface, loading spinner, or
 * unreadable-page state with retry. Extracted from [PageSlot] so that function stays within
 * detekt's 60-line LongMethod limit (the PageCanvas call alone was ~15 of those lines). No
 * behavioural change.
 */
@Composable
@Suppress("LongMethod")
private fun PageSlotContent(
    img: PageImage?,
    loading: Boolean,
    fit: FitMode,
    bookId: String,
    index: Int,
    vm: ReaderViewModel,
    rightToLeft: Boolean,
    pagerVertical: Boolean,
    onPagerLockChanged: (Boolean) -> Unit,
    onEdgeSwipe: (Boolean) -> Unit,
    onTapZone: (TapZone) -> Unit,
    spreadSide: SpreadSide,
    onBaseReady: () -> Unit,
    zoomSteps: Flow<Float>?,
    onCropDecided: ((CropRect?) -> Unit)?,
    onBackgroundColour: (Color) -> Unit,
    onInvalidate: () -> Unit,
    dark: Boolean,
    strip: StripPage? = null,
    onLongPressPage: ((Int) -> Unit)? = null,
    lockedScale: Float? = null,
    onScaleSettled: ((Float) -> Unit)? = null,
    snapshot: Bitmap? = null,
    isOffscreen: Boolean = false,
) {
    // Draw-observed colour state for §4. The colour is NEVER read in composition: one
    // lifecycle-aware collector writes it into draw-observed state, so a slider drag
    // repaints at 120 Hz without recomposing PageCanvas (or any sibling slot).
    val lifecycleOwner = LocalLifecycleOwner.current
    // Seeded from the StateFlow's current value, not NEUTRAL: the collector only runs after
    // the first composition, so a neutral seed shows uncorrected → graded on every first
    // frame for anyone with a colour grade (lead follow-up on #46).
    val colourState = remember(vm) {
        mutableStateOf(readerRenderingState(vm.renderingPrefs.value).colour)
    }
    LaunchedEffect(vm) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.renderingPrefs.collect { colourState.value = readerRenderingState(it).colour }
        }
    }
    val upscaler = rememberUpscaler(vm)
    val failedPages by vm.failedPages.collectAsStateWithLifecycle()
    val failedReasons by vm.failedPageReasons.collectAsStateWithLifecycle()
    val pageFailed = index in failedPages
    when {
        img != null && !pageFailed -> PageCanvas(
            page = img,
            modifier = Modifier.darkPages(dark),
            pageIndex = index,
            bookId = bookId,
            cache = vm.tileCache,
            fitMode = fit,
            rightToLeft = rightToLeft,
            pagerVertical = pagerVertical,
            onPagerLockChanged = onPagerLockChanged,
            onEdgeSwipe = onEdgeSwipe,
            onTapZone = onTapZone,
            onLongPressPage = onLongPressPage,
        lockedScale = lockedScale,
        onScaleSettled = onScaleSettled,
            spreadSide = spreadSide,
            onBaseReady = onBaseReady,
            baseLayer = { w, h -> vm.baseLayer(index, img, w, h) },
            zoomSteps = zoomSteps,
            onCropDecided = onCropDecided,
            onBackgroundColour = onBackgroundColour,
            colour = colourState,
            upscaler = upscaler,
            // The user's crop setting, except for a PDF: see cropApplies.
            cropEnabled = rememberCropEnabled(vm),
            autoBackground = rememberAutoBackground(vm),
            onDoubleTapInWindow = strip?.onDoubleTap,
            onTapInWindow = strip?.onTap,
            maxBaseWidth = strip?.maxBaseWidth,
            placeholder = snapshot,
            isOffscreen = isOffscreen,
        )
        loading -> Box(
            Modifier.fillMaxSize(),
            contentAlignment = if (strip != null) Alignment.TopCenter else Alignment.Center,
        ) {
            val snap = snapshot?.takeUnless { it.isRecycled }
            if (snap != null) {
                Image(
                    bitmap = snap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = if (strip != null) ContentScale.FillWidth else ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().darkPages(dark),
                )
            } else {
                DelayedPageSpinner()
            }
        }
        // A settled load with no image must not spin forever: say so, and offer a retry
        // that clears both the cached entry and the failure mark.
        // A broken page must still be tapped past: tap zones are the one way to turn that never
        // depends on the page being drawable.
        else -> Box(
            Modifier.fillMaxSize()
                .pointerInput(rightToLeft, spreadSide) {
                    detectTapGestures { at ->
                        onTapZone(spreadSide.zoneAt(at.x, at.y, size.width, size.height, rightToLeft))
                    }
                }
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            val errorRes = when (failedReasons[index]) {
                PageReadError.NETWORK_TIMEOUT -> R.string.reader_page_network_timeout
                PageReadError.DECODE_ERROR -> R.string.reader_page_decode_error
                null -> R.string.reader_page_unreadable
            }
            val pageErrorInk = if (LocalInkGlass.current.isDark || dark) {
                Color.White
            } else {
                MaterialTheme.colorScheme.onBackground
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(errorRes), color = pageErrorInk)
                Button(onClick = onInvalidate) {
                    Text(stringResource(R.string.reader_retry))
                }
            }
        }
    }
}

/**
 * The book's effective reading prefs: its own per-book overrides over the global defaults.
 * PDFs honour the user's global [ReaderPrefs.pageLayout] (default SINGLE) rather than overriding
 * it to CONTINUOUS_VERTICAL (#23).
 */
@Suppress("UNUSED_PARAMETER")
internal fun readingPrefsFor(global: ReaderPrefs, book: BookPrefs?, isPdf: Boolean): ReaderPrefs =
    global.overriddenBy(book)

/** Maps a [RotationLock] preference to the corresponding Android [ActivityInfo] orientation constant (#29). */
internal fun rotationLockToOrientation(lock: RotationLock): Int = when (lock) {
    RotationLock.SYSTEM -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    RotationLock.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    RotationLock.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
}

@Composable
private fun ReaderLoadBackHandler(
    onBack: (() -> Unit)?,
    ui: ReaderUiState,
    onClose: () -> Unit,
) {
    val canExitImmediately = onBack != null && !ui.passwordRequired &&
        (ui.loading || ui.error != null || ui.pageCount == 0)
    BackHandler(enabled = canExitImmediately) {
        onClose()
        onBack?.invoke()
    }
}

private const val COLD_LOAD_SPINNER_DELAY_MS = 250L
private const val COLD_LOAD_SPINNER_STROKE_DP = 2.5f

/** Subtle centered spinner shown only when an uncached page load exceeds 250ms (#62). */
@Composable
private fun DelayedPageSpinner() {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(COLD_LOAD_SPINNER_DELAY_MS)
        visible = true
    }
    if (visible) {
        CircularProgressIndicator(strokeWidth = COLD_LOAD_SPINNER_STROKE_DP.dp)
    }
}
