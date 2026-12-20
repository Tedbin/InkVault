@file:Suppress("TooManyFunctions")

package com.inkvault.feature.settings

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkvault.core.data.NextBookOrder
import com.inkvault.core.data.NextBookScope
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.data.settings.MAX_PAGE_TURN_MS
import com.inkvault.core.data.settings.MAX_SCROLL_STEP_PERCENT
import com.inkvault.core.data.settings.MIN_PAGE_TURN_MS
import com.inkvault.core.data.settings.MIN_SCROLL_STEP_PERCENT
import com.inkvault.core.data.settings.NightMode
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.core.data.settings.RenderingPrefs
import com.inkvault.core.data.settings.RotationLock
import com.inkvault.core.data.settings.withColour
import com.inkvault.core.data.settings.withUpscaler
import com.inkvault.core.gpu.ColourPanel
import com.inkvault.core.gpu.Upscaler
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.InkVaultTheme
import com.inkvault.core.ui.PageHeader
import com.inkvault.core.ui.PageTitle
import com.inkvault.model.FitMode
import com.inkvault.model.PageLayout
import com.inkvault.model.PageTransition
import com.inkvault.model.ReadingFlow

@Composable
fun SettingsScreen(
    onOpenRemote: () -> Unit = {},
    onAddLocation: () -> Unit = {},
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    vm: SettingsViewModel = hiltViewModel(),
    locationsVm: LocationsViewModel = hiltViewModel(),
) {
    val app by vm.appPrefs.collectAsStateWithLifecycle()
    val reader by vm.readerPrefs.collectAsStateWithLifecycle()
    val rendering by vm.renderingPrefs.collectAsStateWithLifecycle()
    val locations by locationsVm.locations.collectAsStateWithLifecycle()
    // The screen previews the theme it configures: what you toggle is what you get.
    val dark = when (app.nightMode) {
        NightMode.ON -> true
        NightMode.OFF -> false
        NightMode.SYSTEM -> isSystemInDarkTheme()
    }
    InkVaultTheme(darkTheme = dark, dynamicColor = app.dynamicColour, trueBlack = app.trueBlack) {
        SettingsContent(
            app = app,
            reader = reader,
            rendering = rendering,
            actions = SettingsActions(
                onNightMode = vm::setNightMode,
                onDynamicColour = vm::setDynamicColour,
                onTrueBlack = vm::setTrueBlack,
                onShowHiddenFolders = vm::setShowHiddenFolders,
                onOpenGenericArchives = vm::setOpenGenericArchives,
                onOpenImageFolders = vm::setOpenImageFolders,
                onReadingFlow = vm::setReadingFlow,
                onFitMode = vm::setFitMode,
                onReader = vm::updateReader,
                onCacheSize = vm::setCacheSize,
                onRendering = vm::updateRendering,
                onRemoveLocation = locationsVm::remove,
                onDocumentCovers = locationsVm::setDocumentCovers,
                onColorPalette = vm::setColorPalette,
                onShowContinueReading = vm::setShowContinueReading,
            onShowPinnedFolders = vm::setShowPinnedFolders,
                onWifiPrefetchNextVolume = vm::setWifiPrefetchNextVolume,
                onAutoSyncProgress = vm::setAutoSyncProgress,
            ),
            locations = locations,
            onOpenRemote = onOpenRemote,
            onAddLocation = onAddLocation,
            onBack = onBack,
            modifier = modifier,
        )
    }
}

/** Top-level Settings categories for the two-level IA (#40). */
internal enum class SettingsCategory {
    APPEARANCE,
    LIBRARY,
    READER,
    REMOTE_SYNC,
    STORAGE,
    BACKUP_ABOUT,
}

@Composable
@Suppress("LongMethod")
fun SettingsContent(
    app: AppPrefs,
    reader: ReaderPrefs,
    rendering: RenderingPrefs,
    actions: SettingsActions,
    onOpenRemote: () -> Unit = {},
    onAddLocation: () -> Unit = {},
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    locations: List<StorageLocation> = emptyList(),
) {
    var activeCategory by rememberSaveable { mutableStateOf<SettingsCategory?>(null) }
    BackHandler(enabled = activeCategory != null) { activeCategory = null }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            PageHeader(
                modifier = Modifier.statusBarsPadding(),
                navigation = {
                    val navAction: (() -> Unit)? = if (activeCategory != null) {
                        { activeCategory = null }
                    } else {
                        onBack
                    }
                    if (navAction != null) {
                        IconButton(onClick = navAction, modifier = Modifier.size(A11y.MinTouchTarget)) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.settings_back),
                            )
                        }
                    }
                },
            ) {
                PageTitle(stringResource(activeCategory?.titleRes() ?: R.string.settings_title))
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            when (activeCategory) {
                null -> SettingsCategoryIndex(onSelect = { activeCategory = it })
                SettingsCategory.APPEARANCE -> {
                    SettingsCard { GeneralGroup(app, actions) }
                }
                SettingsCategory.LIBRARY -> {
                    SettingsCard {
                        locations.forEach { LocationRow(it, actions.onRemoveLocation) }
                        AddStorageLocationRow(onAdd = onAddLocation)
                        LibraryGroup(app, actions)
                    }
                }
                SettingsCategory.READER -> {
                    SettingsCard { ReaderGroup(reader, actions) }
                    GroupHeader(R.string.settings_group_rendering)
                    SettingsCard { RenderingDetailsGroup(rendering, actions) }
                }
                SettingsCategory.REMOTE_SYNC -> {
                    SettingsCard {
                        RemoteServersRow(onOpen = onOpenRemote)
                        SwitchSettingRow(
                            titleRes = R.string.settings_wifi_prefetch_next,
                            checked = app.wifiPrefetchNextVolume,
                            onChange = actions.onWifiPrefetchNextVolume,
                            descriptionRes = R.string.settings_wifi_prefetch_next_desc,
                        )
                        SwitchSettingRow(
                            titleRes = R.string.settings_auto_sync_progress,
                            checked = app.autoSyncProgress,
                            onChange = actions.onAutoSyncProgress,
                            descriptionRes = R.string.settings_auto_sync_progress_desc,
                        )
                    }
                }
                SettingsCategory.STORAGE -> {
                    SettingsCard {
                        CacheSizeRow(valueMiB = app.cacheSizeMiB, onChange = actions.onCacheSize)
                        StorageCacheRow()
                    }
                }
                SettingsCategory.BACKUP_ABOUT -> {
                    GroupHeader(R.string.backup_title)
                    SettingsCard { BackupSection() }
                    GroupHeader(R.string.settings_group_about)
                    SettingsCard {
                        AboutRow()
                        OpenSourceLicencesRow()
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingsCategoryIndex(onSelect: (SettingsCategory) -> Unit) {
    SettingsCard {
        SettingsCategory.entries.forEach { category ->
            SettingsCategoryRow(
                icon = category.icon(),
                title = stringResource(category.titleRes()),
                subtitle = stringResource(category.subtitleRes()),
                onClick = { onSelect(category) },
            )
        }
    }
}

@Composable
private fun SettingsCategoryRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun SettingsCategory.icon(): ImageVector = when (this) {
    SettingsCategory.APPEARANCE -> Icons.Outlined.Palette
    SettingsCategory.LIBRARY -> Icons.Outlined.FolderCopy
    SettingsCategory.READER -> Icons.Outlined.AutoStories
    SettingsCategory.REMOTE_SYNC -> Icons.Outlined.CloudSync
    SettingsCategory.STORAGE -> Icons.Outlined.Storage
    SettingsCategory.BACKUP_ABOUT -> Icons.Outlined.Backup
}

private fun SettingsCategory.titleRes(): Int = when (this) {
    SettingsCategory.APPEARANCE -> R.string.settings_cat_appearance
    SettingsCategory.LIBRARY -> R.string.settings_cat_library
    SettingsCategory.READER -> R.string.settings_cat_reader
    SettingsCategory.REMOTE_SYNC -> R.string.settings_cat_remote_sync
    SettingsCategory.STORAGE -> R.string.settings_cat_storage
    SettingsCategory.BACKUP_ABOUT -> R.string.settings_cat_backup_about
}

private fun SettingsCategory.subtitleRes(): Int = when (this) {
    SettingsCategory.APPEARANCE -> R.string.settings_cat_appearance_desc
    SettingsCategory.LIBRARY -> R.string.settings_cat_library_desc
    SettingsCategory.READER -> R.string.settings_cat_reader_desc
    SettingsCategory.REMOTE_SYNC -> R.string.settings_cat_remote_sync_desc
    SettingsCategory.STORAGE -> R.string.settings_cat_storage_desc
    SettingsCategory.BACKUP_ABOUT -> R.string.settings_cat_backup_about_desc
}

@Composable
private fun RenderingDetailsGroup(rendering: RenderingPrefs, actions: SettingsActions) {
    // Reader Display and Settings share this panel and the same global rendering preferences.
    ColourPanel(
        state = rendering.colour,
        onChange = { actions.onRendering { current -> current.withColour(it) } },
    )
    SegmentedSettingRow(
        options = Upscaler.entries,
        selected = rendering.upscaler,
        onSelect = { actions.onRendering { current -> current.withUpscaler(it) } },
        labelRes = ::upscalerLabelRes,
        descriptionRes = R.string.settings_upscaler_desc,
    )
    if (rendering.enhanceEnabled) {
        Text(
            stringResource(R.string.settings_enhance_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    SwitchSettingRow(
        titleRes = R.string.settings_auto_background,
        checked = rendering.autoBackground,
        onChange = { on -> actions.onRendering { it.copy(autoBackground = on) } },
        descriptionRes = R.string.settings_auto_background_desc,
    )
    SwitchSettingRow(
        titleRes = R.string.settings_crop,
        checked = rendering.cropEnabled,
        onChange = { on -> actions.onRendering { it.copy(cropEnabled = on) } },
        descriptionRes = R.string.settings_crop_desc,
    )
}

@Composable
private fun GeneralGroup(app: AppPrefs, actions: SettingsActions) {
    Column {
        ThemePreviewRow(app = app, actions = actions)
        SegmentedSettingRow(
            options = NightMode.entries,
            selected = app.nightMode,
            onSelect = actions.onNightMode,
            labelRes = ::nightModeLabelRes,
            descriptionRes = R.string.settings_night_mode_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_dynamic_colour,
            checked = app.dynamicColour,
            onChange = actions.onDynamicColour,
            descriptionRes = R.string.settings_dynamic_colour_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_true_black,
            checked = app.trueBlack,
            onChange = actions.onTrueBlack,
            descriptionRes = R.string.settings_true_black_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_show_hidden,
            checked = app.showHiddenFolders,
            onChange = actions.onShowHiddenFolders,
            descriptionRes = R.string.settings_show_hidden_desc,
        )
    }
}

@Composable
private fun LibraryGroup(app: AppPrefs, actions: SettingsActions) {
    Column {
        SwitchSettingRow(
            titleRes = R.string.settings_show_continue_reading,
            checked = app.showContinueReading,
            onChange = actions.onShowContinueReading,
            descriptionRes = R.string.settings_show_continue_reading_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_show_pinned_folders,
            checked = app.showPinnedFolders,
            onChange = actions.onShowPinnedFolders,
            descriptionRes = R.string.settings_show_pinned_folders_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_generic_archives,
            checked = app.openGenericArchives,
            onChange = actions.onOpenGenericArchives,
            descriptionRes = R.string.settings_generic_archives_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_image_folders,
            checked = app.openImageFolders,
            onChange = actions.onOpenImageFolders,
            descriptionRes = R.string.settings_image_folders_desc,
        )
    }
}

@Composable
private fun ReaderGroup(reader: ReaderPrefs, actions: SettingsActions) {
    Column {
        SegmentedSettingRow(
            options = ReadingFlow.entries,
            selected = reader.readingFlow,
            onSelect = actions.onReadingFlow,
            labelRes = ::readingFlowLabelRes,
            descriptionRes = R.string.settings_reading_flow_desc,
        )
        PickerSettingRow(
            titleRes = R.string.settings_fit_mode_title,
            options = FitMode.entries,
            selected = reader.fitMode,
            onSelect = actions.onFitMode,
            labelRes = ::fitModeLabelRes,
        )
        LayoutRows(reader, actions)
        AnimationRows(reader, actions)
        SegmentedSettingRow(
            options = RotationLock.entries,
            selected = reader.rotationLock,
            onSelect = { lock -> actions.onReader { it.copy(rotationLock = lock) } },
            labelRes = ::rotationLockLabelRes,
            descriptionRes = R.string.settings_rotation_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_thumbnail_strip,
            checked = reader.thumbnailStrip,
            onChange = { on -> actions.onReader { it.copy(thumbnailStrip = on) } },
            descriptionRes = R.string.settings_thumbnail_strip_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_keep_screen_on,
            checked = reader.keepScreenOn,
            onChange = { on -> actions.onReader { it.copy(keepScreenOn = on) } },
            descriptionRes = R.string.settings_keep_screen_on_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_use_cutout,
            checked = reader.useCutout,
            onChange = { on -> actions.onReader { it.copy(useCutout = on) } },
            descriptionRes = R.string.settings_use_cutout_desc,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_volume_keys,
            checked = reader.volumeKeysTurnPages,
            onChange = { on -> actions.onReader { it.copy(volumeKeysTurnPages = on) } },
            descriptionRes = R.string.settings_volume_keys_desc,
        )
        AutoAdvanceRows(reader, actions)
    }
}

/** §5.2 auto-advance: on/off, plus where and how it looks for the next book. */
@Composable
private fun AutoAdvanceRows(reader: ReaderPrefs, actions: SettingsActions) {
    SwitchSettingRow(
        titleRes = R.string.settings_auto_advance,
        checked = reader.autoAdvance,
        onChange = { on -> actions.onReader { it.copy(autoAdvance = on) } },
        descriptionRes = R.string.settings_auto_advance_desc,
    )
    SegmentedSettingRow(
        options = NextBookScope.entries,
        selected = reader.nextBookScope,
        onSelect = { scope -> actions.onReader { it.copy(nextBookScope = scope) } },
        labelRes = ::nextBookScopeLabelRes,
        descriptionRes = R.string.settings_next_book_scope_desc,
    )
    SegmentedSettingRow(
        options = NextBookOrder.entries,
        selected = reader.nextBookOrder,
        onSelect = { order -> actions.onReader { it.copy(nextBookOrder = order) } },
        labelRes = ::nextBookOrderLabelRes,
        descriptionRes = R.string.settings_next_book_order_desc,
    )
}

/** §5.2's animation tuning: how long a page turn takes, and how far a strip scrolls per step. */
@Composable
private fun AnimationRows(reader: ReaderPrefs, actions: SettingsActions) {
    NumberSliderRow(
        valueLabelRes = R.string.settings_page_turn_value,
        value = reader.pageTurnMs,
        range = MIN_PAGE_TURN_MS..MAX_PAGE_TURN_MS,
        onChange = { ms -> actions.onReader { it.copy(pageTurnMs = ms) } },
        descriptionRes = R.string.settings_page_turn_desc,
    )
    NumberSliderRow(
        valueLabelRes = R.string.settings_scroll_step_value,
        value = reader.scrollStepPercent,
        range = MIN_SCROLL_STEP_PERCENT..MAX_SCROLL_STEP_PERCENT,
        onChange = { percent -> actions.onReader { it.copy(scrollStepPercent = percent) } },
        descriptionRes = R.string.settings_scroll_step_desc,
    )
}

/**
 * Page layout and transition. Radio rows, like the fit modes: four of each will not fit a
 * segmented row on a narrow phone.
 */
@Composable
private fun LayoutRows(reader: ReaderPrefs, actions: SettingsActions) {
    PickerSettingRow(
        titleRes = R.string.settings_page_layout_title,
        options = PageLayout.entries,
        selected = reader.pageLayout,
        onSelect = { layout -> actions.onReader { it.copy(pageLayout = layout) } },
        labelRes = ::pageLayoutLabelRes,
    )
    PickerSettingRow(
        titleRes = R.string.settings_page_transition_title,
        options = PageTransition.entries,
        selected = reader.transition,
        onSelect = { transition -> actions.onReader { it.copy(transition = transition) } },
        labelRes = ::transitionLabelRes,
    )
}

@Composable
private fun GroupHeader(titleRes: Int, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(titleRes),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = 16.dp, top = 16.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

/** A group's rows on one rounded tonal card, so sections read as units without dividers. */
@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), content = content)
    }
}
