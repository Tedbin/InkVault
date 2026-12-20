package com.absolutex.feature.reader

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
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
import androidx.compose.material.icons.outlined.Brightness6
import androidx.compose.material.icons.outlined.ScreenRotation
import androidx.compose.material.icons.outlined.StayCurrentLandscape
import androidx.compose.material.icons.outlined.StayCurrentPortrait
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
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
import com.absolutex.core.data.settings.DEFAULT_READER_BRIGHTNESS
import com.absolutex.core.data.settings.ReaderPrefs
import com.absolutex.core.data.settings.RotationLock
import com.absolutex.core.ui.AbsxNetworkRatePill
import com.absolutex.core.ui.AbsxShimmerPlaceholder
import com.absolutex.core.ui.AbsxSignalKind
import com.absolutex.core.ui.Ink
import com.absolutex.core.ui.Motion
import com.absolutex.core.ui.rememberHaptics
import com.absolutex.core.ui.tabular
import com.absolutex.model.FitContext
import com.absolutex.model.ReadingFlow
import com.absolutex.model.TocEntry
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class ReaderPanel { NONE, MODE, LIGHT, PAGES, DISPLAY }

/** Live network transfer snapshot used by the reader's buffering rate pill. */
internal data class ReaderTransferStatus(
    val bytesPerSecond: Long = 0L,
    val bufferedPages: Int = 0,
    val targetBufferPages: Int = 0,
)

private const val BYTES_PER_KB = 1024.0
private const val BYTES_PER_MB = 1024.0 * 1024.0
private const val SEEK_PREVIEW_THUMB_WIDTH_PX = 160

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
 * Mihon / Kotatsu-inspired reader chrome:
 * - Always-on minimal page & clock HUD pill when chrome is hidden (toggleable)
 * - In-reader custom brightness + extra-dim OLED night overlay
 * - Buffering transfer-rate pill (auto-hides when prefetch buffer is full)
 * - Floating translucent top bar + detached RTL-aware seek pill with drag preview card
 * - Compact 5-button quick dock (Mode / Rotate / Light / Pages / Display)
 */
@Composable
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

    LaunchedEffect(visible) {
        if (!visible) activePanel = ReaderPanel.NONE
    }

    ApplyWindowBrightness(enabled = customBrightnessEnabled, brightness = customBrightness)

    val shown = (dragging?.roundToInt() ?: page) + 1
    val percent = ((shown * 100f) / pageCount.coerceAtLeast(1)).roundToInt().coerceIn(0, 100)
    val subtitle = "$shown / $pageCount · $percent%"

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
            enter = fadeIn(Motion.enter()),
            exit = fadeOut(Motion.exit()),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 10.dp),
        ) {
            MinimalReadingHud(page = shown, pageCount = pageCount, percent = percent)
        }

        // Real-time transfer-rate micro-pill while prefetching; auto-hides once buffer is full.
        val ratePillLabel = transferStatus?.let {
            formatTransferRatePill(it.bytesPerSecond, it.bufferedPages, it.targetBufferPages)
        }
        AnimatedVisibility(
            visible = ratePillLabel != null,
            enter = fadeIn(Motion.enter()),
            exit = fadeOut(Motion.exit()),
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

        // Top bar
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(Motion.enter()) { -it } + fadeIn(Motion.enter()),
            exit = slideOutVertically(Motion.exit()) { -it } + fadeOut(Motion.exit()),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            ReaderTopBar(
                title = title,
                subtitle = subtitle,
                onSettings = onSettings,
                bookId = bookId,
                showEnhance = readerShowsEnhance(isTextEpub = false),
                enhanceEnabled = enhanceEnabled,
            )
        }

        // Bottom floating seek pill + expandable quick sheet + 5-button dock
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(Motion.enter()) { it } + fadeIn(Motion.enter()),
            exit = slideOutVertically(Motion.exit()) { it } + fadeOut(Motion.exit()),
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
                optionsVm = optionsVm,
            )
        }

        TapGuide(rightToLeft = prefs.readingFlow == ReadingFlow.RTL)
    }
}

@Composable
private fun ApplyWindowBrightness(enabled: Boolean, brightness: Float) {
    val activity = LocalContext.current as? Activity ?: return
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
private fun MinimalReadingHud(page: Int, pageCount: Int, percent: Int) {
    var clock by remember { mutableStateOf(formatCurrentTime()) }
    LaunchedEffect(Unit) {
        while (true) {
            clock = formatCurrentTime()
            delay(30_000L)
        }
    }
    Surface(
        color = Color.Black.copy(alpha = 0.56f),
        shape = RoundedCornerShape(14.dp),
    ) {
        Text(
            text = stringResource(R.string.reader_hud_status, page, pageCount, percent, clock),
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = Color.White.copy(alpha = 0.9f),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun SeekPreviewCard(
    targetIndex: Int,
    pageCount: Int,
    strip: (suspend (index: Int, width: Int) -> Bitmap?)?,
) {
    val thumb by produceState<Bitmap?>(initialValue = null, key1 = targetIndex, key2 = strip) {
        value = strip?.invoke(targetIndex, SEEK_PREVIEW_THUMB_WIDTH_PX)
    }
    Surface(
        color = Ink.ScrimSolid,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, Ink.Hairline),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (strip != null) {
                Box(
                    modifier = Modifier
                        .width(72.dp)
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Ink.Panel)
                        .border(1.dp, Ink.Hairline, RoundedCornerShape(8.dp)),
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
                style = MaterialTheme.typography.labelLarge.tabular(),
                color = Ink.Paper,
                maxLines = 1,
            )
        }
    }
}

private fun formatCurrentTime(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

@Composable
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
    optionsVm: ReaderOptionsViewModel = hiltViewModel(),
) {
    val haptics = rememberHaptics()
    val indicator = stringResource(R.string.reader_page_indicator_desc, shown, pageCount)
    val seekLabel = stringResource(R.string.reader_seek_desc)
    val maxPanelHeight = (LocalConfiguration.current.screenHeightDp * 0.52f).dp
    val isRtl = prefs.readingFlow == ReadingFlow.RTL

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Expandable quick-settings card directly above the seek pill
        if (activePanel != ReaderPanel.NONE) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.96f),
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 4.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .heightIn(max = maxPanelHeight),
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (activePanel) {
                        ReaderPanel.MODE -> ModeQuickPanel(bookId = bookId, prefs = prefs, fitFor = fitFor)
                        ReaderPanel.LIGHT -> LightQuickPanel(
                            customBrightnessEnabled = customBrightnessEnabled,
                            onCustomBrightnessEnabledChange = onCustomBrightnessEnabledChange,
                            customBrightness = customBrightness,
                            onCustomBrightnessChange = onCustomBrightnessChange,
                            extraDim = extraDim,
                            onExtraDimChange = onExtraDimChange,
                            hudVisible = hudVisible,
                            onHudVisibleChange = onHudVisibleChange,
                        )
                        ReaderPanel.PAGES -> PagesQuickPanel(
                            page = page,
                            pageCount = pageCount,
                            bookId = bookId,
                            strip = strip,
                            toc = toc,
                            onSeek = onSeek,
                            onExport = onExport,
                        )
                        ReaderPanel.DISPLAY -> ReaderDisplayPanel(onBack = { onSelectPanel(ReaderPanel.DISPLAY) })
                        ReaderPanel.NONE -> Unit
                    }
                }
            }
        }

        // Drag preview card directly above the seek pill while scrubbing pages.
        AnimatedVisibility(
            visible = dragging != null,
            enter = fadeIn(Motion.enter()),
            exit = fadeOut(Motion.exit()),
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            val targetIndex = (dragging?.roundToInt() ?: page).coerceIn(0, (pageCount - 1).coerceAtLeast(0))
            SeekPreviewCard(
                targetIndex = targetIndex,
                pageCount = pageCount,
                strip = strip,
            )
        }

        // Detached Mihon-style floating seek pill
        FloatingSeekPill(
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
        )

        // Compact 5-button bottom dock
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DockActionButton(
                    icon = Icons.Outlined.AutoStories,
                    label = stringResource(R.string.reader_dock_mode),
                    selected = activePanel == ReaderPanel.MODE,
                    onClick = { onSelectPanel(ReaderPanel.MODE) },
                    modifier = Modifier.weight(1f),
                )
                val (rotIcon, rotLabel) = when (prefs.rotationLock) {
                    RotationLock.SYSTEM -> Icons.Outlined.ScreenRotation to stringResource(R.string.reader_dock_rotate_auto)
                    RotationLock.PORTRAIT -> Icons.Outlined.StayCurrentPortrait to stringResource(R.string.reader_dock_rotate_portrait)
                    RotationLock.LANDSCAPE -> Icons.Outlined.StayCurrentLandscape to stringResource(R.string.reader_dock_rotate_landscape)
                }
                DockActionButton(
                    icon = rotIcon,
                    label = rotLabel,
                    selected = prefs.rotationLock != RotationLock.SYSTEM,
                    onClick = {
                        haptics.tick()
                        val next = when (prefs.rotationLock) {
                            RotationLock.SYSTEM -> RotationLock.PORTRAIT
                            RotationLock.PORTRAIT -> RotationLock.LANDSCAPE
                            RotationLock.LANDSCAPE -> RotationLock.SYSTEM
                        }
                        optionsVm.setRotation(next)
                    },
                    modifier = Modifier.weight(1f),
                )
                DockActionButton(
                    icon = Icons.Outlined.Brightness6,
                    label = stringResource(R.string.reader_dock_light),
                    selected = activePanel == ReaderPanel.LIGHT || customBrightnessEnabled || extraDim > 0.01f,
                    onClick = { onSelectPanel(ReaderPanel.LIGHT) },
                    modifier = Modifier.weight(1f),
                )
                DockActionButton(
                    icon = Icons.Outlined.ViewCarousel,
                    label = stringResource(R.string.reader_dock_pages),
                    selected = activePanel == ReaderPanel.PAGES,
                    onClick = { onSelectPanel(ReaderPanel.PAGES) },
                    modifier = Modifier.weight(1f),
                )
                DockActionButton(
                    icon = Icons.Outlined.Tune,
                    label = stringResource(R.string.reader_dock_display),
                    selected = activePanel == ReaderPanel.DISPLAY,
                    onClick = { onSelectPanel(ReaderPanel.DISPLAY) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun FloatingSeekPill(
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
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { onPrevBook?.invoke() },
                enabled = onPrevBook != null,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = stringResource(R.string.reader_prev_book),
                )
            }
            Text(
                text = if (isRtl) "$pageCount" else "$shown",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 30.dp),
            )
            Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                val dir = if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides dir) {
                    PageSlider(page, pageCount, dragging, onDrag, onSeek, seekLabel, indicator)
                }
            }
            Text(
                text = if (isRtl) "$shown" else "$pageCount",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 30.dp),
            )
            IconButton(
                onClick = { onNextBook?.invoke() },
                enabled = onNextBook != null,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = stringResource(R.string.reader_next_book),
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
    modifier: Modifier = Modifier,
) {
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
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
private fun ModeQuickPanel(
    bookId: String,
    prefs: ReaderPrefs,
    fitFor: FitContext?,
) {
    fitFor?.let {
        Text(
            text = stringResource(R.string.reader_section_fit),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FitRow(prefs, it)
    }
    Text(
        text = stringResource(R.string.reader_section_flow),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    BookOptionsRow(bookId, prefs)
}

@Composable
private fun LightQuickPanel(
    customBrightnessEnabled: Boolean,
    onCustomBrightnessEnabledChange: (Boolean) -> Unit,
    customBrightness: Float,
    onCustomBrightnessChange: (Float) -> Unit,
    extraDim: Float,
    onExtraDimChange: (Float) -> Unit,
    hudVisible: Boolean,
    onHudVisibleChange: (Boolean) -> Unit,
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
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Slider(
        value = extraDim,
        onValueChange = onExtraDimChange,
        valueRange = 0f..0.7f,
        modifier = Modifier.fillMaxWidth(),
    )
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
}

@Composable
private fun PagesQuickPanel(
    page: Int,
    pageCount: Int,
    bookId: String,
    strip: (suspend (index: Int, width: Int) -> Bitmap?)?,
    toc: List<TocEntry>,
    onSeek: (Int) -> Unit,
    onExport: suspend () -> Uri?,
) {
    var showToc by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.reader_page_indicator, page + 1, pageCount),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageSlider(
    page: Int,
    pageCount: Int,
    dragging: Float?,
    onDrag: (Float?) -> Unit,
    onSeek: (Int) -> Unit,
    seekLabel: String,
    indicator: String,
) {
    val haptics = rememberHaptics()
    Slider(
        value = dragging ?: page.toFloat(),
        onValueChange = {
            if (it.roundToInt() != (dragging ?: page.toFloat()).roundToInt()) haptics.tick()
            onDrag(it)
        },
        onValueChangeFinished = {
            dragging?.let {
                haptics.confirm()
                onSeek(it.roundToInt())
            }
            onDrag(null)
        },
        valueRange = 0f..(pageCount - 1).toFloat().coerceAtLeast(0f),
        track = { SliderDefaults.Track(it, drawStopIndicator = null) },
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = seekLabel
                stateDescription = indicator
            },
    )
}
