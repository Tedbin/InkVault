package com.inkvault.feature.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.ui.GlassChoicePill
import com.inkvault.core.ui.GlassCircleBadge
import com.inkvault.core.ui.GlassDivider
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.rememberHaptics
import com.inkvault.model.RemotePerfConfig

private const val GIB_BYTES = 1024L * 1024L * 1024L
private const val HALF_GIB_BYTES = 512L * 1024L * 1024L
private const val FLAGSHIP_RAM_GIB = 10
private const val BALANCED_RAM_GIB = 6

@Composable
internal fun RemotePerfGroup(
    app: AppPrefs,
    totalRamBytes: Long,
    actions: SettingsActions,
) {
    val cpuCores = remember { Runtime.getRuntime().availableProcessors().coerceAtLeast(1) }
    val ramGb = remember(totalRamBytes) {
        ((totalRamBytes + HALF_GIB_BYTES) / GIB_BYTES).toInt().coerceAtLeast(1)
    }
    val effective = remember(app, totalRamBytes, cpuCores) {
        app.resolvedRemotePerf(totalRamBytes, cpuCores)
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DevicePerfBanner(
            ramGb = ramGb,
            cpuCores = cpuCores,
            autoTune = app.remotePerfAutoTune,
            effective = effective,
        )
        SwitchSettingRow(
            titleRes = R.string.settings_perf_auto_tune,
            checked = app.remotePerfAutoTune,
            onChange = actions.onRemotePerfAutoTune,
            descriptionRes = R.string.settings_perf_auto_tune_desc,
        )
        PerfTuningRows(effective = effective, actions = actions)
        AnimatedVisibility(visible = !app.remotePerfAutoTune) {
            RestoreDefaultsFooter(onReset = actions.onResetRemotePerf)
        }
    }
}

@Composable
private fun PerfTuningRows(
    effective: RemotePerfConfig,
    actions: SettingsActions,
) {
    GlassDivider()
    PerfOptionRow(
        titleRes = R.string.settings_perf_smb_buffer_title,
        descriptionRes = R.string.settings_perf_smb_buffer_desc,
        options = RemotePerfConfig.SMB_BUFFER_OPTIONS_KB,
        selected = effective.smbReadBufferKb,
        label = { kb -> formatKbOrMb(kb) },
        onSelect = actions.onSmbReadBufferKb,
    )
    GlassDivider()
    PerfOptionRow(
        titleRes = R.string.settings_perf_pdf_cache_title,
        descriptionRes = R.string.settings_perf_pdf_cache_desc,
        options = RemotePerfConfig.PDF_CACHE_OPTIONS_MB,
        selected = effective.pdfRemoteCacheMb,
        label = { mb -> stringResource(R.string.settings_perf_unit_mb, mb) },
        onSelect = actions.onPdfRemoteCacheMb,
    )
    GlassDivider()
    PerfOptionRow(
        titleRes = R.string.settings_perf_pdf_prefetch_title,
        descriptionRes = R.string.settings_perf_pdf_prefetch_desc,
        options = RemotePerfConfig.PDF_PREFETCH_OPTIONS_KB,
        selected = effective.pdfPrefetchChunkKb,
        label = { kb -> formatKbOrMb(kb) },
        onSelect = actions.onPdfPrefetchChunkKb,
    )
    GlassDivider()
    PerfOptionRow(
        titleRes = R.string.settings_perf_cover_concurrency_title,
        descriptionRes = R.string.settings_perf_cover_concurrency_desc,
        options = RemotePerfConfig.COVER_CONCURRENCY_OPTIONS,
        selected = effective.coverConcurrency,
        label = { count -> stringResource(R.string.settings_perf_concurrency_value, count) },
        onSelect = actions.onRemoteCoverConcurrency,
    )
}

@Composable
private fun DevicePerfBanner(
    ramGb: Int,
    cpuCores: Int,
    autoTune: Boolean,
    effective: RemotePerfConfig,
) {
    val glass = LocalInkGlass.current
    val tierRes = when {
        ramGb >= FLAGSHIP_RAM_GIB -> R.string.settings_perf_tier_flagship
        ramGb >= BALANCED_RAM_GIB -> R.string.settings_perf_tier_balanced
        else -> R.string.settings_perf_tier_lite
    }
    val modeLabel = if (autoTune) {
        stringResource(R.string.settings_perf_mode_auto, stringResource(tierRes))
    } else {
        stringResource(R.string.settings_perf_mode_manual)
    }
    val summary = stringResource(
        R.string.settings_perf_effective_summary,
        formatKbOrMb(effective.smbReadBufferKb),
        stringResource(R.string.settings_perf_unit_mb, effective.pdfRemoteCacheMb),
        formatKbOrMb(effective.pdfPrefetchChunkKb),
        effective.coverConcurrency,
    )
    Surface(
        shape = RoundedCornerShape(InkRadius.Control),
        color = glass.pillFill,
        border = BorderStroke(InkDefaults.HairlineWidth, glass.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassCircleBadge(icon = Icons.Outlined.Memory)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.settings_perf_device_info, ramGb, cpuCores),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = modeLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = glass.accentIce,
                )
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PerfOptionRow(
    titleRes: Int,
    descriptionRes: Int,
    options: List<Int>,
    selected: Int,
    label: @Composable (Int) -> String,
    onSelect: (Int) -> Unit,
) {
    val haptics = rememberHaptics()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                GlassChoicePill(
                    label = label(option),
                    selected = option == selected,
                    onClick = {
                        if (option != selected) haptics.select()
                        onSelect(option)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun RestoreDefaultsFooter(onReset: () -> Unit) {
    val haptics = rememberHaptics()
    Column(modifier = Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(6.dp))
        OutlinedButton(
            onClick = {
                haptics.select()
                onReset()
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp),
        ) {
            Icon(Icons.Outlined.RestartAlt, contentDescription = null)
            Spacer(Modifier.padding(horizontal = 4.dp))
            Text(stringResource(R.string.settings_perf_restore_defaults))
        }
    }
}

@Composable
private fun formatKbOrMb(kb: Int): String = if (kb >= RemotePerfConfig.BYTES_PER_KIB) {
    stringResource(R.string.settings_perf_unit_mb, kb / RemotePerfConfig.BYTES_PER_KIB)
} else {
    stringResource(R.string.settings_perf_unit_kb, kb)
}
