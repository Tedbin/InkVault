package com.inkvault.feature.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.data.settings.NightMode

private val WarmPaperBg = Color(0xFFFAF9F6)
private val WarmPaperCard = Color(0xFFEDEBE6)
private val WarmPaperAccent = Color(0xFF2563EB)
private val WarmPaperInk = Color(0xFF141517)

private val GraphiteBg = Color(0xFF0E1013)
private val GraphiteCard = Color(0xFF1A1E24)
private val GraphiteAccent = Color(0xFF60A5FA)
private val GraphiteInk = Color(0xFFECEEF2)

private val OledBg = Color(0xFF000000)
private val OledCard = Color(0xFF121417)
private val OledAccent = Color(0xFF60A5FA)
private val OledInk = Color(0xFFEDEDED)

private const val ACCENT_BAR_WIDTH_FRACTION = 0.55f

/**
 * Visual theme preset cards (UI_DESIGN_SPEC §4.5): Warm Paper, Graphite Dark, and OLED True Black.
 * Selecting a preset updates NightMode + TrueBlack in one tap while keeping the granular switches below.
 */
@Composable
internal fun ThemePreviewRow(app: AppPrefs, actions: SettingsActions) {
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = when (app.nightMode) {
        NightMode.ON -> true
        NightMode.OFF -> false
        NightMode.SYSTEM -> systemDark
    }
    val selectedPreset = when {
        !effectiveDark -> ThemePreset.WARM_PAPER
        app.trueBlack -> ThemePreset.OLED_BLACK
        else -> ThemePreset.GRAPHITE_DARK
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ThemePreset.entries.forEach { preset ->
            ThemePreviewCard(
                preset = preset,
                selected = selectedPreset == preset,
                onClick = { applyPreset(preset, actions) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

private fun applyPreset(preset: ThemePreset, actions: SettingsActions) {
    when (preset) {
        ThemePreset.WARM_PAPER -> {
            actions.onNightMode(NightMode.OFF)
            actions.onTrueBlack(false)
        }
        ThemePreset.GRAPHITE_DARK -> {
            actions.onNightMode(NightMode.ON)
            actions.onTrueBlack(false)
        }
        ThemePreset.OLED_BLACK -> {
            actions.onNightMode(NightMode.ON)
            actions.onTrueBlack(true)
        }
    }
}

private enum class ThemePreset(
    @param:StringRes val labelRes: Int,
    val bg: Color,
    val card: Color,
    val accent: Color,
    val ink: Color,
) {
    WARM_PAPER(
        labelRes = R.string.settings_theme_warm_paper,
        bg = WarmPaperBg,
        card = WarmPaperCard,
        accent = WarmPaperAccent,
        ink = WarmPaperInk,
    ),
    GRAPHITE_DARK(
        labelRes = R.string.settings_theme_graphite_dark,
        bg = GraphiteBg,
        card = GraphiteCard,
        accent = GraphiteAccent,
        ink = GraphiteInk,
    ),
    OLED_BLACK(
        labelRes = R.string.settings_theme_oled_black,
        bg = OledBg,
        card = OledCard,
        accent = OledAccent,
        ink = OledInk,
    ),
}

@Composable
private fun ThemePreviewCard(
    preset: ThemePreset,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    val borderWidth = if (selected) 2.dp else 1.dp
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = preset.bg,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(22.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(preset.card),
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(22.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(preset.card),
                )
            }
            Box(
                Modifier
                    .fillMaxWidth(ACCENT_BAR_WIDTH_FRACTION)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(preset.accent),
            )
            Text(
                text = stringResource(preset.labelRes),
                style = MaterialTheme.typography.labelSmall,
                color = preset.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.Start),
            )
        }
    }
}
