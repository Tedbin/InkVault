package com.absolutex.feature.reader

import com.absolutex.core.data.settings.MAX_READER_BRIGHTNESS
import com.absolutex.core.data.settings.MAX_READER_EXTRA_DIM
import com.absolutex.core.data.settings.MIN_READER_BRIGHTNESS
import com.absolutex.core.data.settings.MIN_READER_EXTRA_DIM
import com.absolutex.core.data.settings.RotationLock
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.absolutex.core.data.BookPrefs
import com.absolutex.core.data.BookPrefsDao
import com.absolutex.core.data.settings.ReaderPrefs
import com.absolutex.core.data.settings.RenderingPrefsSource
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.absolutex.model.PageLayout
import com.absolutex.model.ReadingFlow
import kotlinx.coroutines.flow.Flow
import com.absolutex.core.data.settings.SettingsWriter
import com.absolutex.core.data.settings.fitFor
import com.absolutex.model.FitContext
import com.absolutex.model.FitMode
import com.absolutex.model.PageOrientation
import com.absolutex.model.ScreenOrientation
import androidx.compose.ui.platform.LocalConfiguration
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

/** Reader options changed while reading, as opposed to in the settings screen (§5.2). */
@HiltViewModel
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

    /** Rotation is app-wide, like in settings: it is how the device is held, not a trait of a book. */
    fun setRotation(lock: RotationLock) {
        viewModelScope.launch { writer.updateReader { it.copy(rotationLock = lock) } }
    }

    /** App-wide, like rotation: dark pages suit the room the reader is in, not one book. */
    fun setDarkPages(on: Boolean) {
        viewModelScope.launch { writer.updateReader { it.copy(darkPages = on) } }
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
 * Per-book reading flow and page layout (§5.2's "per-book override plus global default"). Chosen
 * here, they stay with the book: a manga keeps reading right to left without the whole library
 * following it.
 */
@Composable
internal fun BookOptionsRow(
    bookId: String,
    prefs: ReaderPrefs,
    vm: ReaderOptionsViewModel = hiltViewModel(),
) {
    OptionRow {
        ReadingFlow.entries.forEach { flow ->
            OptionButton(stringResource(flowLabel(flow)), flow == prefs.readingFlow) {
                vm.setFlow(bookId, flow)
            }
        }
    }
    // Rotation sat only in the settings screen, so from inside a book there was no way to turn it.
    OptionRow {
        RotationLock.entries.forEach { lock ->
            OptionButton(stringResource(rotationLabel(lock)), lock == prefs.rotationLock) { vm.setRotation(lock) }
        }
    }
    OptionRow {
        OptionButton(stringResource(R.string.reader_dark_pages), prefs.darkPages) { vm.setDarkPages(!prefs.darkPages) }
        val crop by vm.cropEnabled.collectAsStateWithLifecycle(initialValue = true)
        OptionButton(stringResource(R.string.reader_crop), crop) { vm.setCrop(!crop) }
    }
    OptionRow {
        PageLayout.entries.forEach { layout ->
            OptionButton(stringResource(layoutLabel(layout)), layout == prefs.pageLayout) {
                vm.setLayout(bookId, layout)
            }
        }
    }
}

/**
 * A row of options that wraps onto the next line instead of scrolling sideways. The rows used to
 * scroll, which hid the chips past the right edge of a phone (Dark pages and Trim margins were
 * never seen, and nothing said the row scrolled), so every chip is now on screen.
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
