package com.inkvault.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.data.settings.AppPrefsSource
import com.inkvault.core.data.settings.ColorPalette
import com.inkvault.core.data.settings.NightMode
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.core.data.settings.ReaderPrefsSource
import com.inkvault.core.data.settings.RenderingPrefs
import com.inkvault.core.data.settings.RenderingPrefsSource
import com.inkvault.core.data.settings.SettingsWriter
import com.inkvault.model.FitMode
import com.inkvault.model.ReadingFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Settings screen state. Collects the read-only contract sources and forwards every edit to
 * [SettingsWriter]; the transform itself lives in SettingsReductions so it stays JVM-testable.
 */
@HiltViewModel
@Suppress("TooManyFunctions")
class SettingsViewModel @Inject constructor(
    appSource: AppPrefsSource,
    readerSource: ReaderPrefsSource,
    renderingSource: RenderingPrefsSource,
    private val writer: SettingsWriter,
) : ViewModel() {

    // Contract sources are plain Flows, so materialise with the contract defaults as seed.
    val appPrefs: StateFlow<AppPrefs> =
        appSource.appPrefs.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppPrefs())

    val readerPrefs: StateFlow<ReaderPrefs> = readerSource.readerPrefs.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        ReaderPrefs(),
    )

    val renderingPrefs: StateFlow<RenderingPrefs> = renderingSource.renderingPrefs.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        RenderingPrefs(),
    )

    fun setNightMode(mode: NightMode) {
        viewModelScope.launch { writer.updateApp { it.withNightMode(mode) } }
    }

    fun setDynamicColour(enabled: Boolean) {
        viewModelScope.launch { writer.updateApp { it.withDynamicColour(enabled) } }
    }

    fun setTrueBlack(enabled: Boolean) {
        viewModelScope.launch { writer.updateApp { it.withTrueBlack(enabled) } }
    }

    /** Orthogonal colour palette choice independent of dark mode policy (#40). */
    fun setColorPalette(palette: ColorPalette) {
        viewModelScope.launch {
            writer.updateApp {
                it.copy(colorPalette = palette, dynamicColour = palette == ColorPalette.DYNAMIC)
            }
        }
    }

    /** Toggle visibility of the Continue Reading strip above the Comics grid (#41). */
    fun setShowContinueReading(show: Boolean) {
        viewModelScope.launch { writer.updateApp { it.copy(showContinueReading = show) } }
    }

    /** Toggle visibility of the Pinned SMB Folders strip on the Home screen (#50). */
    fun setShowPinnedFolders(show: Boolean) {
        viewModelScope.launch { writer.updateApp { it.copy(showPinnedFolders = show) } }
    }

    /** Toggle automatic Wi-Fi prefetching of the next volume at the last 20% (#43). */
    fun setWifiPrefetchNextVolume(enabled: Boolean) {
        viewModelScope.launch { writer.updateApp { it.copy(wifiPrefetchNextVolume = enabled) } }
    }

    /** Toggle automatic reading progress/bookmark/favourite sync (#45). */
    fun setAutoSyncProgress(enabled: Boolean) {
        viewModelScope.launch { writer.updateApp { it.copy(autoSyncProgress = enabled) } }
    }

    fun setCacheSize(requestedMiB: Int) {
        // Clamp-then-write (see clampCacheSizeMiB): a corrupt store self-heals on next edit.
        viewModelScope.launch { writer.updateApp { it.withCacheSize(requestedMiB) } }
    }

    fun setShowHiddenFolders(show: Boolean) {
        viewModelScope.launch { writer.updateApp { it.withShowHiddenFolders(show) } }
    }

    fun setOpenGenericArchives(open: Boolean) {
        viewModelScope.launch { writer.updateApp { it.withOpenGenericArchives(open) } }
    }

    fun setOpenImageFolders(open: Boolean) {
        viewModelScope.launch { writer.updateApp { it.withOpenImageFolders(open) } }
    }

    fun setReadingFlow(flow: ReadingFlow) {
        viewModelScope.launch { writer.updateReader { it.withReadingFlow(flow) } }
    }

    fun setFitMode(mode: FitMode) {
        viewModelScope.launch { writer.updateReader { it.withFitMode(mode) } }
    }

    fun updateReader(change: (ReaderPrefs) -> ReaderPrefs) {
        viewModelScope.launch { writer.updateReader(change) }
    }

    fun updateRendering(change: (RenderingPrefs) -> RenderingPrefs) {
        viewModelScope.launch { writer.updateRendering(change) }
    }
}
