package com.inkvault.feature.reader

import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.inkvault.core.data.settings.DEFAULT_READER_BRIGHTNESS
import com.inkvault.core.data.settings.MAX_PAGE_TURN_MS
import com.inkvault.core.data.settings.MIN_PAGE_TURN_MS
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.core.ui.AbsxNetworkRatePill
import com.inkvault.core.ui.AbsxShimmerPlaceholder
import com.inkvault.core.ui.AbsxSignalKind
import com.inkvault.core.ui.Ink
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.Motion
import com.inkvault.core.ui.NocturneGlassPalette
import com.inkvault.core.ui.rememberHaptics
import com.inkvault.core.ui.tabular
import com.inkvault.model.FitContext
import com.inkvault.model.PageTransition
import com.inkvault.model.ReadingFlow
import com.inkvault.model.Spreads
import com.inkvault.model.TocEntry
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class ReaderPanel { NONE, LAYOUT, DISPLAY, PAGES, MORE }

/** Live network transfer snapshot used by the reader's buffering rate pill. */
internal data class ReaderTransferStatus(
    val bytesPerSecond: Long = 0L,
    val bufferedPages: Int = 0,
    val targetBufferPages: Int = 0,
)

private const val BYTES_PER_KB = 1024.0
private const val BYTES_PER_MB = 1024.0 * 1024.0
private const val SEEK_PREVIEW_THUMB_WIDTH_PX = 192
private val TOP_CHROME_SLIDE_DP = 16.dp
private val BOTTOM_CHROME_SLIDE_DP = 20.dp
private const val LANDSCAPE_SHORT_HEIGHT_DP = 500
private const val LANDSCAPE_CHROME_RESERVE_DP = 196
private const val MIN_LANDSCAPE_PANEL_HEIGHT_DP = 112
private const val MAX_LANDSCAPE_PANEL_FRACTION = 0.42f
private const val PORTRAIT_PANEL_FRACTION = 0.62f
private const val MIN_PORTRAIT_PANEL_HEIGHT_DP = 180

/**
 * Maximum height for an expanded reader bottom panel so [ReaderTopBar] always stays visible
 * and interactive in both portrait and short landscape viewports (#30).
 */
internal fun readerPanelMaxHeightDp(screenHeightDp: Int, isLandscape: Boolean): Int {
    if (isLandscape || screenHeightDp < LANDSCAPE_SHORT_HEIGHT_DP) {
        val fractionCap = (screenHeightDp * MAX_LANDSCAPE_PANEL_FRACTION).roundToInt()
        val available = (screenHeightDp - LANDSCAPE_CHROME_RESERVE_DP).coerceAtLeast(MIN_LANDSCAPE_PANEL_HEIGHT_DP)
        return minOf(available, fractionCap.coerceAtLeast(MIN_LANDSCAPE_PANEL_HEIGHT_DP))
    }
    return (screenHeightDp * PORTRAIT_PANEL_FRACTION).roundToInt().coerceAtLeast(MIN_PORTRAIT_PANEL_HEIGHT_DP)
}

/** Hide adjacent-book skip buttons when neither previous nor next book is available (#34). */
internal fun shouldShowAdjacentBookButtons(hasPrev: Boolean, hasNext: Boolean): Boolean = hasPrev || hasNext

/**
 * Formats a compact tabular transfer speed + prefetch buffer label for [AbsxNetworkRatePill].
 * Returns `null` when buffering is complete (`bufferedPages >= targetBufferPages`) or inactive
 * (`targetBufferPages <= 0`), so the pill auto-hides and never occludes the reading surface.
 */
internal fun formatTransferRatePill(
    bytesPerSecond: Long,
    bufferedPages: Int,
    targetBufferPages: Int,
): String? {
    if (targetBufferPages <= 0 || bufferedPages >= targetBufferPages) return null
    val clampedBuffered = bufferedPages.coerceAtLeast(0)
    val rate = when {
        bytesPerSecond <= 0L -> "—"
        bytesPerSecond < BYTES_PER_KB -> "$bytesPerSecond B/s"
        bytesPerSecond < BYTES_PER_MB -> "${String.format(Locale.US, "%.0f", bytesPerSecond / BYTES_PER_KB)} KB/s"
        else -> "${String.format(Locale.US, "%.1f", bytesPerSecond / BYTES_PER_MB)} MB/s"
    }
    return "$rate · $clampedBuffered/$targetBufferPages"
}

/**
 * Editorial dark-room reader chrome (UI Spec §4.4):
 * - Always-on minimal page & clock HUD pill when chrome is hidden (toggleable)
 * - In-reader custom brightness + extra-dim OLED night overlay
 * - Buffering transfer-rate pill (auto-hides when prefetch buffer is full)
 * - Dark-room gradient top bar + bottom dual-tier floating island (`24dp` radius)
 * - Drag preview thumbnail bubble committing seek on release (#18, #21)
 * - 4-item quick dock (Layout / Display / Pages / More)
 */
@Composable
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
internal fun ReaderChrome(
    visible: Boolean,
    page: Int,
    pageCount: Int,
    title: String,
    onSettings: (() -> Unit)?,
    onSeek: (Int) -> Unit,
    onDismiss: () -> Unit,
    bookId: String,
    strip: (suspend (index: Int, width: Int) -> Bitmap?)?,
    toc: List<TocEntry>,
    onExport: suspend () -> Uri?,
    fitFor: FitContext?,
    prefs: ReaderPrefs,
    enhanceEnabled: Boolean = false,
    onPrevBook: (() -> Unit)? = null,
    onNextBook: (() -> Unit)? = null,
    transferStatus: ReaderTransferStatus? = null,
    onBack: (() -> Unit)? = null,
    isPdf: Boolean = false,
    currentSpread: IntRange? = null,
    onAddToLibrary: (() -> Unit)? = null,
    longPressedPage: Int? = null,
    onDismissLongPress: () -> Unit = {},
    onExportPage: (suspend (Int) -> Uri?)? = null,
    onSetPageAsCover: (suspend (Int) -> Boolean)? = null,
    onSearchClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    optionsVm: ReaderOptionsViewModel = hiltViewModel(),
) {
    if (pageCount <= 0) return

    val hudVisible = prefs.readerShowHud
    val customBrightnessEnabled = prefs.readerCustomBrightness != null
    var lastCustomBrightness by rememberSaveable {
        mutableFloatStateOf(prefs.readerCustomBrightness ?: DEFAULT_READER_BRIGHTNESS)
    }
    LaunchedEffect(prefs.readerCustomBrightness) {
        prefs.readerCustomBrightness?.let { lastCustomBrightness = it }
    }
    val customBrightness = prefs.readerCustomBrightness ?: lastCustomBrightness
    val extraDim = prefs.readerExtraDim
    var activePanel by rememberSaveable { mutableStateOf(ReaderPanel.NONE) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    var showJumpDialog by rememberSaveable { mutableStateOf(false) }
    var showThumbGrid by rememberSaveable { mutableStateOf(false) }
    var showTopToc by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(visible) {
        if (!visible) activePanel = ReaderPanel.NONE
    }

    // Back priority: collapse expanded bottom panel -> hide chrome HUD -> exit reader.
    BackHandler(enabled = activePanel != ReaderPanel.NONE || visible) {
        when (resolveReaderBackAction(activePanel != ReaderPanel.NONE, visible)) {
            ReaderBackAction.CLOSE_PANEL -> activePanel = ReaderPanel.NONE
            ReaderBackAction.HIDE_CHROME -> onDismiss()
            ReaderBackAction.EXIT_READER -> Unit
        }
    }

    ApplyWindowBrightness(enabled = customBrightnessEnabled, brightness = customBrightness)

    val shown = (dragging?.roundToInt() ?: page) + 1
    val effectiveSpread = if (dragging != null) {
        val idx = dragging!!.roundToInt().coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        idx..idx
    } else {
        currentSpread ?: (page..page)
    }
    val rangeText = Spreads.formatRange(effectiveSpread, pageCount)
    val percent = (((effectiveSpread.last + 1) * 100f) / pageCount.coerceAtLeast(1)).roundToInt().coerceIn(0, 100)
    val subtitle = "$rangeText · $percent%"
    val density = LocalDensity.current
    val topSlidePx = with(density) { TOP_CHROME_SLIDE_DP.roundToPx() }
    val bottomSlidePx = with(density) { BOTTOM_CHROME_SLIDE_DP.roundToPx() }

    Box(modifier.fillMaxSize()) {
        // Extra-dim scrim for OLED night reading below minimum hardware brightness.
        if (extraDim > 0.01f) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = extraDim.coerceIn(0f, 0.7f))),
            )
        }

        // Minimal always-on reading HUD pill when chrome is hidden.
        AnimatedVisibility(
            visible = !visible && hudVisible,
            enter = fadeIn(Motion.chrome()),
            exit = fadeOut(Motion.chrome()),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 10.dp),
        ) {
            MinimalReadingHud(rangeText = rangeText, percent = percent, forceDarkChrome = prefs.darkPages)
        }

        // Real-time transfer-rate micro-pill while prefetching; auto-hides once buffer is full.
        val ratePillLabel = transferStatus?.let {
            formatTransferRatePill(it.bytesPerSecond, it.bufferedPages, it.targetBufferPages)
        }
        AnimatedVisibility(
            visible = ratePillLabel != null,
            enter = fadeIn(Motion.chrome()),
            exit = fadeOut(Motion.chrome()),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = if (visible) 72.dp else 10.dp, end = 12.dp),
        ) {
            AbsxNetworkRatePill(
                label = ratePillLabel.orEmpty(),
                signal = AbsxSignalKind.CACHING,
            )
        }

        // Top dark-room bar: slides -16dp + fade over 180ms (UI Spec §5.1)
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(Motion.chrome()) { -topSlidePx } + fadeIn(Motion.chrome()),
            exit = slideOutVertically(Motion.chrome()) { -topSlidePx } + fadeOut(Motion.chrome()),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            ReaderTopBar(
                title = title,
                subtitle = subtitle,
                onSettings = onSettings,
                bookId = bookId,
                showEnhance = false,
                enhanceEnabled = enhanceEnabled,
                onBack = onBack,
                onTocClick = if (isPdf) { { showTopToc = true } } else null,
                hasToc = toc.isNotEmpty(),
                onSearchClick = onSearchClick,
                onAddToLibrary = onAddToLibrary,
                forceDarkChrome = prefs.darkPages,
            )
        }

        // Bottom dual-tier floating island: slides +20dp + fade over 180ms (UI Spec §5.1)
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(Motion.chrome()) { bottomSlidePx } + fadeIn(Motion.chrome()),
            exit = slideOutVertically(Motion.chrome()) { bottomSlidePx } + fadeOut(Motion.chrome()),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            BottomReaderChrome(
                page = page,
                pageCount = pageCount,
                shown = shown,
                dragging = dragging,
                onDrag = { dragging = it },
                onSeek = onSeek,
                bookId = bookId,
                strip = strip,
                toc = toc,
                onExport = onExport,
                fitFor = fitFor,
                prefs = prefs,
                activePanel = activePanel,
                onSelectPanel = { panel ->
                    activePanel = if (activePanel == panel) ReaderPanel.NONE else panel
                },
                customBrightnessEnabled = customBrightnessEnabled,
                onCustomBrightnessEnabledChange = { enabled ->
                    optionsVm.setCustomBrightness(if (enabled) lastCustomBrightness else null)
                },
                customBrightness = customBrightness,
                onCustomBrightnessChange = { value ->
                    lastCustomBrightness = value
                    optionsVm.setCustomBrightness(value)
                },
                extraDim = extraDim,
                onExtraDimChange = optionsVm::setExtraDim,
                hudVisible = hudVisible,
                onHudVisibleChange = optionsVm::setShowHud,
                onPrevBook = onPrevBook,
                onNextBook = onNextBook,
                onRequestJump = { showJumpDialog = true },
                onRequestThumbGrid = if (strip != null) { { showThumbGrid = true } } else null,
                isPdf = isPdf,
                optionsVm = optionsVm,
            )
        }

        TapGuide(rightToLeft = prefs.readingFlow == ReadingFlow.RTL)

        if (showJumpDialog) {
            JumpToPageDialog(
                currentPage = page,
                pageCount = pageCount,
                onJump = onSeek,
                onDismiss = { showJumpDialog = false },
            )
        }
        if (showThumbGrid && strip != null) {
            ThumbnailGridDialog(
                pageCount = pageCount,
                currentPage = page,
                bookId = bookId,
                strip = strip,
                onJump = onSeek,
                onDismiss = { showThumbGrid = false },
            )
        }
        if (showTopToc) {
            ReaderTocDialog(
                toc = toc,
                onJump = onSeek,
                onDismiss = { showTopToc = false },
            )
        }
        if (longPressedPage != null) {
            PageActionsDialog(
                pageIndex = longPressedPage,
                pageCount = pageCount,
                onExport = { idx -> onExportPage?.invoke(idx) ?: onExport() },
                onSetCover = onSetPageAsCover,
                onDismiss = onDismissLongPress,
            )
        }
    }
}

@Composable
private fun ApplyWindowBrightness(enabled: Boolean, brightness: Float) {
    val activity = LocalActivity.current ?: return
    DisposableEffect(activity, enabled, brightness) {
        val window = activity.window
        val attrs = window.attributes
        attrs.screenBrightness = if (enabled) {
            brightness.coerceIn(0.01f, 1f)
        } else {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.attributes = attrs
        onDispose {
            val reset = window.attributes
            reset.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = reset
        }
    }
}

@Composable
private fun MinimalReadingHud(rangeText: String, percent: Int, forceDarkChrome: Boolean = false) {
    var clock by remember { mutableStateOf(formatCurrentTime()) }
    LaunchedEffect(Unit) {
        while (true) {
            clock = formatCurrentTime()
            delay(30_000L)
        }
    }
    val glass = LocalInkGlass.current
    val darkChrome = glass.isDark || forceDarkChrome
    val palette = if (darkChrome) NocturneGlassPalette else glass
    val textColor = if (darkChrome) Color.White.copy(alpha = 0.9f) else MaterialTheme.colorScheme.onSurface
    Surface(
        color = palette.elevatedFill,
        shape = RoundedCornerShape(InkRadius.Control),
        border = BorderStroke(1.dp, palette.elevatedBorder),
    ) {
        Text(
            text = stringResource(R.string.reader_hud_status_range, rangeText, percent, clock),
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = textColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun SeekPreviewCard(
    targetIndex: Int,
    pageCount: Int,
    strip: (suspend (index: Int, width: Int) -> Bitmap?)?,
    forceDarkChrome: Boolean = false,
) {
    val thumb by produceState<Bitmap?>(initialValue = null, key1 = targetIndex, key2 = strip) {
        value = strip?.invoke(targetIndex, SEEK_PREVIEW_THUMB_WIDTH_PX)
    }
    val glass = LocalInkGlass.current
    val darkChrome = glass.isDark || forceDarkChrome
    val palette = if (darkChrome) NocturneGlassPalette else glass
    val textColor = if (darkChrome) Color.White else MaterialTheme.colorScheme.onSurface
    Surface(
        color = palette.elevatedFill,
        shape = RoundedCornerShape(InkRadius.Card),
        border = BorderStroke(1.dp, palette.elevatedBorder),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (strip != null) {
                Box(
                    modifier = Modifier
                        .width(96.dp)
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (darkChrome) Ink.PanelRaised else palette.coverPlaceholderFill)
                        .border(1.dp, palette.cardBorder, RoundedCornerShape(8.dp)),
                ) {
                    val bitmap = thumb
                    if (bitmap != null && !bitmap.isRecycled) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = stringResource(
                                R.string.reader_page_indicator_desc,
                                targetIndex + 1,
                                pageCount,
                            ),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        AbsxShimmerPlaceholder(modifier = Modifier.fillMaxSize())
                    }
                }
            }
            Text(
                text = stringResource(R.string.reader_page_indicator, targetIndex + 1, pageCount),
                style = MaterialTheme.typography.titleSmall.tabular(),
                color = textColor,
                maxLines = 1,
            )
        }
    }
}

private fun formatCurrentTime(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

@Composable
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
private fun BottomReaderChrome(
    page: Int,
    pageCount: Int,
    shown: Int,
    dragging: Float?,
    onDrag: (Float?) -> Unit,
    onSeek: (Int) -> Unit,
    bookId: String,
    strip: (suspend (index: Int, width: Int) -> Bitmap?)?,
    toc: List<TocEntry>,
    onExport: suspend () -> Uri?,
    fitFor: FitContext?,
    prefs: ReaderPrefs,
    activePanel: ReaderPanel,
    onSelectPanel: (ReaderPanel) -> Unit,
    customBrightnessEnabled: Boolean,
    onCustomBrightnessEnabledChange: (Boolean) -> Unit,
    customBrightness: Float,
    onCustomBrightnessChange: (Float) -> Unit,
    extraDim: Float,
    onExtraDimChange: (Float) -> Unit,
    hudVisible: Boolean,
    onHudVisibleChange: (Boolean) -> Unit,
    onPrevBook: (() -> Unit)?,
    onNextBook: (() -> Unit)?,
    onRequestJump: () -> Unit,
    onRequestThumbGrid: (() -> Unit)?,
    isPdf: Boolean = false,
    optionsVm: ReaderOptionsViewModel = hiltViewModel(),
) {
    val indicator = stringResource(R.string.reader_page_indicator_desc, shown, pageCount)
    val seekLabel = stringResource(R.string.reader_seek_desc)
    val config = LocalConfiguration.current
    val compactLandscape = config.screenHeightDp < LANDSCAPE_SHORT_HEIGHT_DP ||
        config.screenWidthDp > config.screenHeightDp
    val maxPanelHeight = readerPanelMaxHeightDp(config.screenHeightDp, compactLandscape).dp
    val isRtl = prefs.readingFlow == ReadingFlow.RTL
    val glass = LocalInkGlass.current
    val darkChrome = glass.isDark || prefs.darkPages
    val islandPalette = if (darkChrome) NocturneGlassPalette else glass
    val islandInk = if (darkChrome) Color.White else MaterialTheme.colorScheme.onSurface
    val islandMutedInk = if (darkChrome) {
        Color.White.copy(alpha = 0.78f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = if (compactLandscape) 6.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (compactLandscape) 6.dp else 8.dp),
    ) {
        // Expandable quick-settings card directly above the floating island
        if (activePanel != ReaderPanel.NONE) {
            val panelBg = islandPalette.elevatedFill
            val panelScroll = rememberScrollState()
            Surface(
                color = panelBg,
                contentColor = islandInk,
                shape = RoundedCornerShape(InkRadius.Dock),
                border = BorderStroke(1.dp, islandPalette.elevatedBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxPanelHeight),
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .verticalScroll(panelScroll)
                            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(
                            if (activePanel == ReaderPanel.DISPLAY) 6.dp else 10.dp,
                        ),
                    ) {
                    when (activePanel) {
                        ReaderPanel.LAYOUT -> LayoutQuickPanel(
                            bookId = bookId,
                            prefs = prefs,
                            fitFor = fitFor,
                            isPdf = isPdf,
                            optionsVm = optionsVm,
                        )
                        ReaderPanel.DISPLAY -> DisplayQuickPanel(
                            customBrightnessEnabled = customBrightnessEnabled,
                            onCustomBrightnessEnabledChange = onCustomBrightnessEnabledChange,
                            customBrightness = customBrightness,
                            onCustomBrightnessChange = onCustomBrightnessChange,
                            extraDim = extraDim,
                            onExtraDimChange = onExtraDimChange,
                            onBack = { onSelectPanel(ReaderPanel.DISPLAY) },
                        )
                        ReaderPanel.PAGES -> PagesQuickPanel(
                            page = page,
                            pageCount = pageCount,
                            bookId = bookId,
                            strip = strip,
                            toc = toc,
                            onSeek = onSeek,
                            onExport = onExport,
                            onRequestJump = onRequestJump,
                            onRequestThumbGrid = onRequestThumbGrid,
                        )
                        ReaderPanel.MORE -> MoreQuickPanel(
                            prefs = prefs,
                            hudVisible = hudVisible,
                            onHudVisibleChange = onHudVisibleChange,
                            optionsVm = optionsVm,
                        )
                        ReaderPanel.NONE -> Unit
                    }
                    }
                    if (panelScroll.canScrollForward) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(16.dp)
                                .background(Brush.verticalGradient(listOf(Color.Transparent, panelBg))),
                        )
                    }
                }
            }
        }

        // Drag preview card directly above the floating island while scrubbing pages.
        AnimatedVisibility(
            visible = dragging != null,
            enter = fadeIn(Motion.chrome()),
            exit = fadeOut(Motion.chrome()),
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            val targetIndex = (dragging?.roundToInt() ?: page).coerceIn(0, (pageCount - 1).coerceAtLeast(0))
            SeekPreviewCard(
                targetIndex = targetIndex,
                pageCount = pageCount,
                strip = strip,
                forceDarkChrome = prefs.darkPages,
            )
        }

        // Dual-tier floating glass island aligned with active Light/Dark glass palette
        Surface(
            color = islandPalette.elevatedFill,
            contentColor = islandInk,
            shape = RoundedCornerShape(InkRadius.Dock),
            border = BorderStroke(1.dp, islandPalette.elevatedBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Upper tier: enhanced PageSlider + prev/next buttons (52dp)
                SeekBarRow(
                    page = page,
                    pageCount = pageCount,
                    shown = shown,
                    dragging = dragging,
                    onDrag = onDrag,
                    onSeek = onSeek,
                    seekLabel = seekLabel,
                    indicator = indicator,
                    isRtl = isRtl,
                    onPrevBook = onPrevBook,
                    onNextBook = onNextBook,
                    onRequestJump = onRequestJump,
                    primaryInk = islandInk,
                    mutedInk = islandMutedInk,
                    accentInk = islandPalette.accentIce,
                )

                HorizontalDivider(color = islandPalette.divider, thickness = 1.dp)

                // Lower tier: 4-item quick dock (56dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (compactLandscape) 48.dp else 56.dp)
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DockActionButton(
                        icon = Icons.Outlined.AutoStories,
                        label = stringResource(R.string.reader_dock_layout),
                        selected = activePanel == ReaderPanel.LAYOUT,
                        onClick = { onSelectPanel(ReaderPanel.LAYOUT) },
                        accentInk = islandPalette.accentIce,
                        mutedInk = islandMutedInk,
                        modifier = Modifier.weight(1f),
                    )
                    DockActionButton(
                        icon = Icons.Outlined.Tune,
                        label = stringResource(R.string.reader_dock_display),
                        selected = activePanel == ReaderPanel.DISPLAY || customBrightnessEnabled || extraDim > 0.01f,
                        onClick = { onSelectPanel(ReaderPanel.DISPLAY) },
                        accentInk = islandPalette.accentIce,
                        mutedInk = islandMutedInk,
                        modifier = Modifier.weight(1f),
                    )
                    DockActionButton(
                        icon = Icons.Outlined.ViewCarousel,
                        label = stringResource(R.string.reader_dock_pages),
                        selected = activePanel == ReaderPanel.PAGES,
                        onClick = { onSelectPanel(ReaderPanel.PAGES) },
                        accentInk = islandPalette.accentIce,
                        mutedInk = islandMutedInk,
                        modifier = Modifier.weight(1f),
                    )
                    DockActionButton(
                        icon = Icons.Outlined.MoreHoriz,
                        label = stringResource(R.string.reader_dock_more),
                        selected = activePanel == ReaderPanel.MORE,
                        onClick = { onSelectPanel(ReaderPanel.MORE) },
                        accentInk = islandPalette.accentIce,
                        mutedInk = islandMutedInk,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
@Suppress("LongParameterList", "LongMethod")
private fun SeekBarRow(
    page: Int,
    pageCount: Int,
    shown: Int,
    dragging: Float?,
    onDrag: (Float?) -> Unit,
    onSeek: (Int) -> Unit,
    seekLabel: String,
    indicator: String,
    isRtl: Boolean,
    onPrevBook: (() -> Unit)?,
    onNextBook: (() -> Unit)?,
    onRequestJump: () -> Unit,
    primaryInk: Color,
    mutedInk: Color,
    accentInk: Color,
) {
    val pageLabelModifier = Modifier
        .widthIn(min = 44.dp)
        .clip(RoundedCornerShape(8.dp))
        .clickable(onClick = onRequestJump)
        .padding(vertical = 8.dp)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val showBookSkip = shouldShowAdjacentBookButtons(onPrevBook != null, onNextBook != null)
        if (showBookSkip) {
            IconButton(
                onClick = { onPrevBook?.invoke() },
                enabled = onPrevBook != null,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = stringResource(R.string.reader_prev_book),
                    tint = if (onPrevBook != null) primaryInk else primaryInk.copy(alpha = 0.35f),
                )
            }
        }
        Text(
            text = if (isRtl) "$pageCount" else "$shown",
            style = MaterialTheme.typography.labelLarge.tabular(),
            fontWeight = FontWeight.Medium,
            color = primaryInk,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = pageLabelModifier,
        )
        Box(Modifier.weight(1f).clipToBounds()) {
            val dir = if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(LocalLayoutDirection provides dir) {
                PageSlider(
                    page = page,
                    pageCount = pageCount,
                    dragging = dragging,
                    onDrag = onDrag,
                    onSeek = onSeek,
                    seekLabel = seekLabel,
                    indicator = indicator,
                    accentInk = accentInk,
                    inactiveTrackInk = primaryInk.copy(alpha = 0.18f),
                )
            }
        }
        Text(
            text = if (isRtl) "$shown" else "$pageCount",
            style = MaterialTheme.typography.labelLarge.tabular(),
            fontWeight = FontWeight.Medium,
            color = mutedInk,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = pageLabelModifier,
        )
        if (showBookSkip) {
            IconButton(
                onClick = { onNextBook?.invoke() },
                enabled = onNextBook != null,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = stringResource(R.string.reader_next_book),
                    tint = if (onNextBook != null) primaryInk else primaryInk.copy(alpha = 0.35f),
                )
            }
        }
    }
}

@Composable
private fun DockActionButton(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    accentInk: Color,
    mutedInk: Color,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (selected) accentInk else mutedInk
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = contentColor,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LayoutQuickPanel(
    bookId: String,
    prefs: ReaderPrefs,
    fitFor: FitContext?,
    isPdf: Boolean,
    optionsVm: ReaderOptionsViewModel,
) {
    fitFor?.let {
        Text(
            text = stringResource(R.string.reader_section_fit),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FitRow(prefs, it, optionsVm)
    }
    Text(
        text = stringResource(R.string.reader_section_layout),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    BookOptionsRow(bookId, prefs, optionsVm, isPdf = isPdf)
    if (prefs.transition != PageTransition.NONE) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.reader_page_turn_ms, prefs.pageTurnMs),
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
        }
        Slider(
            value = prefs.pageTurnMs.toFloat(),
            onValueChange = { optionsVm.setPageTurnMs(it.roundToInt()) },
            valueRange = MIN_PAGE_TURN_MS.toFloat()..MAX_PAGE_TURN_MS.toFloat(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun DisplayQuickPanel(
    customBrightnessEnabled: Boolean,
    onCustomBrightnessEnabledChange: (Boolean) -> Unit,
    customBrightness: Float,
    onCustomBrightnessChange: (Float) -> Unit,
    extraDim: Float,
    onExtraDimChange: (Float) -> Unit,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.reader_custom_brightness),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = customBrightnessEnabled, onCheckedChange = onCustomBrightnessEnabledChange)
    }
    if (customBrightnessEnabled) {
        Slider(
            value = customBrightness,
            onValueChange = onCustomBrightnessChange,
            valueRange = 0.01f..1f,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.reader_extra_dim),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.reader_percent_value, (extraDim * 100).roundToInt()),
            style = MaterialTheme.typography.labelMedium.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Slider(
        value = extraDim,
        onValueChange = onExtraDimChange,
        valueRange = 0f..0.7f,
        modifier = Modifier.fillMaxWidth(),
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    ReaderDisplayPanel(onBack = onBack)
}

@Composable
@Suppress("LongMethod")
private fun MoreQuickPanel(
    prefs: ReaderPrefs,
    hudVisible: Boolean,
    onHudVisibleChange: (Boolean) -> Unit,
    optionsVm: ReaderOptionsViewModel,
) {
    Text(
        text = stringResource(R.string.reader_rotation_label),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    RotationOptionsRow(prefs, optionsVm)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.reader_keep_screen_on),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = prefs.keepScreenOn, onCheckedChange = optionsVm::setKeepScreenOn)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.reader_auto_advance),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = prefs.autoAdvance, onCheckedChange = optionsVm::setAutoAdvance)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.reader_show_hud),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = hudVisible, onCheckedChange = onHudVisibleChange)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.reader_lock_zoom_across_pages),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = prefs.lockZoomAcrossPages,
            onCheckedChange = optionsVm::setLockZoomAcrossPages,
        )
    }
    Text(
        text = stringResource(R.string.reader_tap_zones_label),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TapZonePresetRow(prefs, optionsVm)
}

@Composable
@Suppress("LongParameterList")
private fun PagesQuickPanel(
    page: Int,
    pageCount: Int,
    bookId: String,
    strip: (suspend (index: Int, width: Int) -> Bitmap?)?,
    toc: List<TocEntry>,
    onSeek: (Int) -> Unit,
    onExport: suspend () -> Uri?,
    onRequestJump: () -> Unit,
    onRequestThumbGrid: (() -> Unit)?,
) {
    var showToc by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.reader_page_indicator, page + 1, pageCount),
            style = MaterialTheme.typography.titleMedium.tabular(),
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onRequestJump)
                .padding(vertical = 6.dp),
        )
        if (onRequestThumbGrid != null) {
            ChromeButton(
                icon = Icons.Outlined.GridView,
                label = stringResource(R.string.reader_pages_grid_desc),
                onClick = onRequestThumbGrid,
            )
        }
        if (toc.isNotEmpty()) {
            ChromeButton(
                icon = Icons.AutoMirrored.Outlined.List,
                label = stringResource(R.string.reader_contents),
                onClick = { showToc = !showToc },
            )
        }
        ExportButton(page, onExport)
    }
    if (showToc && toc.isNotEmpty()) {
        TocPanel(toc, onJump = { onSeek(it); showToc = false })
    }
    strip?.let { ThumbnailStrip(pageCount, page, bookId, onSeek, it) }
    BookmarkBar(bookId, page, pageCount, onJump = onSeek)
}

/**
 * Page progress slider that supports both single-tap seek and continuous dragging (#21).
 *
 * Material 3's [Slider] invokes [onValueChange] and [onValueChangeFinished] synchronously within
 * the same pointer gesture on a track tap, before recomposition updates the hoisted [dragging]
 * parameter. Storing the latest value in a synchronous holder guarantees [onValueChangeFinished]
 * always commits the tapped page index.
 */
@Composable
internal fun PageSlider(
    page: Int,
    pageCount: Int,
    dragging: Float?,
    onDrag: (Float?) -> Unit,
    onSeek: (Int) -> Unit,
    seekLabel: String,
    indicator: String,
    accentInk: Color = Ink.Accent,
    inactiveTrackInk: Color = Color.White.copy(alpha = 0.22f),
) {
    val haptics = rememberHaptics()
    val pendingTarget = remember { arrayOfNulls<Float>(1) }
    Slider(
        value = dragging ?: page.toFloat(),
        onValueChange = { next ->
            val prev = pendingTarget[0] ?: dragging ?: page.toFloat()
            if (next.roundToInt() != prev.roundToInt()) haptics.tick()
            pendingTarget[0] = next
            onDrag(next)
        },
        onValueChangeFinished = {
            val target = pendingTarget[0] ?: dragging
            pendingTarget[0] = null
            target?.let {
                haptics.confirm()
                onSeek(it.roundToInt().coerceIn(0, (pageCount - 1).coerceAtLeast(0)))
            }
            onDrag(null)
        },
        valueRange = 0f..(pageCount - 1).toFloat().coerceAtLeast(0f),
        colors = SliderDefaults.colors(
            thumbColor = accentInk,
            activeTrackColor = accentInk,
            inactiveTrackColor = inactiveTrackInk,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = seekLabel
                stateDescription = indicator
            },
    )
}
