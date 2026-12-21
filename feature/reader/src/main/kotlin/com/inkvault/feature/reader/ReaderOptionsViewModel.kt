@file:Suppress("TooManyFunctions")

package com.inkvault.feature.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.inkvault.core.data.BookPrefs
import com.inkvault.core.data.BookPrefsDao
import com.inkvault.core.data.settings.MAX_PAGE_TURN_MS
import com.inkvault.core.data.settings.MAX_READER_BRIGHTNESS
import com.inkvault.core.data.settings.MAX_READER_EXTRA_DIM
import com.inkvault.core.data.settings.MIN_PAGE_TURN_MS
import com.inkvault.core.data.settings.MIN_READER_BRIGHTNESS
import com.inkvault.core.data.settings.MIN_READER_EXTRA_DIM
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.core.data.settings.RenderingPrefsSource
import com.inkvault.core.data.settings.RotationLock
import com.inkvault.core.data.settings.SettingsWriter
import com.inkvault.core.data.settings.fitFor
import com.inkvault.model.FitContext
import com.inkvault.model.FitMode
import com.inkvault.model.PageLayout
import com.inkvault.model.PageOrientation
import com.inkvault.model.PageTransition
import com.inkvault.model.ReadingFlow
import com.inkvault.model.ScreenOrientation
import com.inkvault.model.TapZonePreset
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Reader options changed while reading, as opposed to in the settings screen (§5.2). */
@HiltViewModel
@Suppress("TooManyFunctions")
class ReaderOptionsViewModel @Inject constructor(
    private val writer: SettingsWriter,
    private val books: BookPrefsDao,
    rendering: RenderingPrefsSource,
) : ViewModel() {

    /** The crop setting, live, so the chip below reads what settings shows. */
    val cropEnabled: Flow<Boolean> = rendering.renderingPrefs.map { it.cropEnabled }.distinctUntilChanged()

    /** App-wide, like dark pages: it is how a scan reads, not a trait of one book. */
    fun setCrop(on: Boolean) {
        viewModelScope.launch { writer.updateRendering { it.copy(cropEnabled = on) } }
    }

    /** Remembers the fit for this shape of screen and page only; other shapes keep theirs. */
    fun setFit(context: FitContext, mode: FitMode) {
        viewModelScope.launch { writer.updateReader { it.copy(fitMemory = it.fitMemory.with(context, mode)) } }
    }

    /** What this book overrides, live: null until it overrides anything. */
    fun bookPrefs(bookId: String): Flow<BookPrefs?> = books.observe(bookId)

    /** A manga reads right to left whatever the global default is; this is where that is said. */
    fun setFlow(bookId: String, flow: ReadingFlow) = editBook(bookId) { it.copy(readingFlow = flow.name) }

    fun setLayout(bookId: String, layout: PageLayout) = editBook(bookId) { it.copy(pageLayout = layout.name) }

    /** Applies [layout] as the app-wide default and clears this book's override so it tracks global (#23). */
    fun setGlobalLayout(bookId: String, layout: PageLayout) {
        viewModelScope.launch {
            writer.updateReader { it.copy(pageLayout = layout) }
            if (bookId.isNotEmpty()) {
                val existing = books.get(bookId)
                if (existing != null) books.upsert(existing.copy(pageLayout = null))
            }
        }
    }

    /** App-wide page-turn transition style (#22). */
    fun setTransition(transition: PageTransition) {
        viewModelScope.launch { writer.updateReader { it.copy(transition = transition) } }
    }

    /** App-wide page-turn animation duration in ms (#22). */
    fun setPageTurnMs(ms: Int) {
        viewModelScope.launch {
            writer.updateReader { it.copy(pageTurnMs = ms.coerceIn(MIN_PAGE_TURN_MS, MAX_PAGE_TURN_MS)) }
        }
    }

    /** Rotation is app-wide, like in settings: it is how the device is held, not a trait of a book. */
    fun setRotation(lock: RotationLock) {
        viewModelScope.launch { writer.updateReader { it.copy(rotationLock = lock) } }
    }

    /** App-wide, like rotation: dark pages suit the room the reader is in, not one book. */
    fun setDarkPages(on: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(darkPages = on) } }
    }

    /** Keep the screen awake while reading, persisted app-wide. */
    fun setKeepScreenOn(on: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(keepScreenOn = on) } }
    }

    /** Auto-advance past the last page, persisted app-wide. */
    fun setAutoAdvance(on: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(autoAdvance = on) } }
    }

    /** Custom window brightness override (null follows system), persisted app-wide. */
    fun setCustomBrightness(brightness: Float?) {
        viewModelScope.launch {
            writer.updateReader {
                it.copy(
                    readerCustomBrightness = brightness?.coerceIn(
                        MIN_READER_BRIGHTNESS,
                        MAX_READER_BRIGHTNESS,
                    ),
                )
            }
        }
    }

    /** OLED extra-dim black overlay alpha (0..0.7), persisted app-wide. */
    fun setExtraDim(alpha: Float) {
        viewModelScope.launch {
            writer.updateReader {
                it.copy(readerExtraDim = alpha.coerceIn(MIN_READER_EXTRA_DIM, MAX_READER_EXTRA_DIM))
            }
        }
    }

    /** Always-on minimal reading HUD pill visibility, persisted app-wide. */
    fun setShowHud(show: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(readerShowHud = show) } }
    }

    /** Automatically switch to dual-page spread in landscape when SINGLE layout is active (#37). */
    fun setAutoDualPageInLandscape(enabled: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(autoDualPageInLandscape = enabled) } }
    }

    /** Shift dual-page spread pairing parity by +1 page (#37). */
    fun setSpreadShiftOffset(shifted: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(spreadShiftOffset = shifted) } }
    }

    /** Choose the 3x3 tap-zone preset (#38). */
    fun setTapZonePreset(preset: TapZonePreset) {
        viewModelScope.launch { writer.updateReader { it.copy(tapZonePreset = preset) } }
    }

    /** Keep current zoom scale when turning pages (#44). */
    fun setLockZoomAcrossPages(locked: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(lockZoomAcrossPages = locked) } }
    }

    private fun editBook(bookId: String, edit: (BookPrefs) -> BookPrefs) {
        if (bookId.isEmpty()) return
        viewModelScope.launch { books.upsert(edit(books.get(bookId) ?: BookPrefs(bookId))) }
    }
}

/** The shape the reader is in now: how the device is held, crossed with the page on screen. */
@Composable
internal fun rememberFitContext(landscapePage: Boolean): FitContext {
    val screen = LocalConfiguration.current
    return FitContext(
        screen = if (screen.screenWidthDp > screen.screenHeightDp) {
            ScreenOrientation.LANDSCAPE
        } else {
            ScreenOrientation.PORTRAIT
        },
        page = if (landscapePage) PageOrientation.LANDSCAPE else PageOrientation.PORTRAIT,
    )
}

/**
 * Per-book reading flow and page layout (§5.2's "per-book override plus global default") plus
 * quick page-turn animation controls (#22, #23).
 */
/** Page layouts applicable to the open document type (#34: hide webtoon strip in PDF mode). */
@Suppress("UNUSED_PARAMETER")
internal fun availablePageLayouts(isPdf: Boolean): List<PageLayout> = PageLayout.entries

@Composable
internal fun BookOptionsRow(
    bookId: String,
    prefs: ReaderPrefs,
    vm: ReaderOptionsViewModel = hiltViewModel(),
    isPdf: Boolean = false,
) {
    OptionRow {
        availablePageLayouts(isPdf).forEach { layout ->
            OptionButton(stringResource(layoutLabel(layout)), layout == prefs.pageLayout) {
                vm.setLayout(bookId, layout)
            }
        }
        OptionButton(stringResource(R.string.reader_apply_global_layout), selected = false) {
            vm.setGlobalLayout(bookId, prefs.pageLayout)
        }
        OptionButton(
            stringResource(R.string.reader_auto_dual_landscape),
            selected = prefs.autoDualPageInLandscape,
        ) {
            vm.setAutoDualPageInLandscape(!prefs.autoDualPageInLandscape)
        }
        OptionButton(
            stringResource(R.string.reader_spread_shift_offset),
            selected = prefs.spreadShiftOffset,
        ) {
            vm.setSpreadShiftOffset(!prefs.spreadShiftOffset)
        }
    }
    val isPortrait = LocalConfiguration.current.orientation != Configuration.ORIENTATION_LANDSCAPE
    if (isPortrait && (prefs.pageLayout == PageLayout.DOUBLE || prefs.pageLayout == PageLayout.DOUBLE_WITH_COVER)) {
        Text(
            text = stringResource(R.string.reader_double_landscape_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    Text(stringResource(R.string.reader_section_direction), style = labelStyle, color = labelColor)
    OptionRow {
        ReadingFlow.entries.forEach { flow ->
            OptionButton(stringResource(flowLabel(flow)), flow == prefs.readingFlow) {
                vm.setFlow(bookId, flow)
            }
        }
    }
    Text(stringResource(R.string.reader_section_processing), style = labelStyle, color = labelColor)
    OptionRow {
        val crop by vm.cropEnabled.collectAsStateWithLifecycle(initialValue = true)
        OptionButton(stringResource(R.string.reader_crop), crop) { vm.setCrop(!crop) }
        OptionButton(stringResource(R.string.reader_dark_pages), prefs.darkPages) { vm.setDarkPages(!prefs.darkPages) }
    }
    Text(stringResource(R.string.reader_section_transition), style = labelStyle, color = labelColor)
    OptionRow {
        PageTransition.entries.forEach { transition ->
            OptionButton(stringResource(transitionLabel(transition)), transition == prefs.transition) {
                vm.setTransition(transition)
            }
        }
    }
}

@Composable
internal fun RotationOptionsRow(
    prefs: ReaderPrefs,
    vm: ReaderOptionsViewModel = hiltViewModel(),
) {
    OptionRow {
        RotationLock.entries.forEach { lock ->
            OptionButton(stringResource(rotationLabel(lock)), lock == prefs.rotationLock) {
                vm.setRotation(lock)
            }
        }
    }
}

/**
 * A row of options that wraps onto the next line instead of scrolling sideways.
 */
@Composable
private fun OptionRow(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

/** One option in a chrome row, as a filter chip: the chosen one is filled and checked. */
@Composable
private fun OptionButton(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label) })
}

private fun flowLabel(flow: ReadingFlow): Int = when (flow) {
    ReadingFlow.LTR -> R.string.reader_flow_ltr
    ReadingFlow.RTL -> R.string.reader_flow_rtl
    ReadingFlow.VERTICAL -> R.string.reader_flow_vertical
}

private fun layoutLabel(layout: PageLayout): Int = when (layout) {
    PageLayout.SINGLE -> R.string.reader_layout_single
    PageLayout.DOUBLE -> R.string.reader_layout_double
    PageLayout.DOUBLE_WITH_COVER -> R.string.reader_layout_cover
    PageLayout.CONTINUOUS_VERTICAL -> R.string.reader_layout_continuous
}

private fun transitionLabel(transition: PageTransition): Int = when (transition) {
    PageTransition.NONE -> R.string.reader_transition_none
    PageTransition.SLIDE -> R.string.reader_transition_slide
    PageTransition.PAGE_OVER -> R.string.reader_transition_page_over
    PageTransition.REVEAL -> R.string.reader_transition_reveal
}

/**
 * The chrome's fit control. What it sets is remembered against the current shape of screen and
 * page (§5.2), so turning the phone, or reaching a double-page spread, brings back what was chosen
 * there rather than overwriting it.
 */
@Composable
internal fun FitRow(
    prefs: ReaderPrefs,
    context: FitContext,
    vm: ReaderOptionsViewModel = hiltViewModel(),
) {
    val current = prefs.fitFor(context)
    OptionRow {
        FitMode.entries.forEach { mode ->
            OptionButton(stringResource(fitLabel(mode)), mode == current) { vm.setFit(context, mode) }
        }
    }
}

private fun fitLabel(mode: FitMode): Int = when (mode) {
    FitMode.FIT_SCREEN -> R.string.reader_fit_screen
    FitMode.FIT_WIDTH -> R.string.reader_fit_width
    FitMode.FIT_HEIGHT -> R.string.reader_fit_height
    FitMode.FULL_SIZE -> R.string.reader_fit_full
}

private fun rotationLabel(lock: RotationLock): Int = when (lock) {
    RotationLock.SYSTEM -> R.string.reader_rotation_auto
    RotationLock.PORTRAIT -> R.string.reader_rotation_portrait
    RotationLock.LANDSCAPE -> R.string.reader_rotation_landscape
}

@Composable
internal fun TapZonePresetRow(
    prefs: ReaderPrefs,
    vm: ReaderOptionsViewModel = hiltViewModel(),
) {
    OptionRow {
        TapZonePreset.entries.forEach { preset ->
            OptionButton(stringResource(tapZonePresetLabel(preset)), preset == prefs.tapZonePreset) {
                vm.setTapZonePreset(preset)
            }
        }
    }
}

private fun tapZonePresetLabel(preset: TapZonePreset): Int = when (preset) {
    TapZonePreset.CLASSIC -> R.string.reader_tap_preset_classic
    TapZonePreset.L_SHAPED -> R.string.reader_tap_preset_l_shaped
    TapZonePreset.TOP_BOTTOM -> R.string.reader_tap_preset_top_bottom
    TapZonePreset.INVERTED -> R.string.reader_tap_preset_inverted
}
