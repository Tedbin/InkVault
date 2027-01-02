package com.inkvault.feature.settings

import com.inkvault.core.data.settings.ColorPalette
import com.inkvault.core.data.settings.NightMode
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.core.data.settings.RenderingPrefs
import com.inkvault.model.FitMode
import com.inkvault.model.ReadingFlow

/** Every edit the content can make, so SettingsContent stays a pure function of state + actions. */
data class SettingsActions(
    val onNightMode: (NightMode) -> Unit,
    val onDynamicColour: (Boolean) -> Unit,
    val onTrueBlack: (Boolean) -> Unit,
    val onShowHiddenFolders: (Boolean) -> Unit,
    val onOpenGenericArchives: (Boolean) -> Unit,
    val onOpenImageFolders: (Boolean) -> Unit,
    val onReadingFlow: (ReadingFlow) -> Unit,
    val onFitMode: (FitMode) -> Unit,
    /** Every other reader setting: a plain field edit needs no reducer and no action of its own. */
    val onReader: ((ReaderPrefs) -> ReaderPrefs) -> Unit,
    val onCacheSize: (Int) -> Unit,
    /** Rendering edits, clamped in SettingsReductions before they reach the store. */
    val onRendering: ((RenderingPrefs) -> RenderingPrefs) -> Unit,
    /** Removes a storage location, its grant and its books. */
    val onRemoveLocation: (String) -> Unit = {},
    val onDocumentCovers: (Boolean) -> Unit = {},
    val onColorPalette: (ColorPalette) -> Unit = {},
    val onShowContinueReading: (Boolean) -> Unit = {},
    val onShowPinnedFolders: (Boolean) -> Unit = {},
    val onWifiPrefetchNextVolume: (Boolean) -> Unit = {},
    val onAutoSyncProgress: (Boolean) -> Unit = {},
    val onRemotePerfAutoTune: (Boolean) -> Unit = {},
    val onSmbReadBufferKb: (Int) -> Unit = {},
    val onPdfRemoteCacheMb: (Int) -> Unit = {},
    val onPdfPrefetchChunkKb: (Int) -> Unit = {},
    val onRemoteCoverConcurrency: (Int) -> Unit = {},
    val onResetRemotePerf: () -> Unit = {},
)
