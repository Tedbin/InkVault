package com.inkvault.feature.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import com.inkvault.core.data.settings.ColorPalette
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass

private val WarmPaperBg = Color(0xFFF5F4F0)
private val WarmPaperCard = Color(0xFFFFFFFF)
private val WarmPaperAccent = Color(0xFF1D4ED8)
private val WarmPaperInk = Color(0xFF141822)

private val GraphiteBg = Color(0xFF090C14)
private val GraphiteCard = Color(0xFF1D1530)
private val GraphiteAccent = Color(0xFFA8CBFF)
private val GraphiteInk = Color(0xFFF0F3FA)

private val DynamicBg = Color(0xFF141925)
private val DynamicCard = Color(0xFF232C40)
private val DynamicAccent = Color(0xFF93C5FD)
private val DynamicInk = Color(0xFFE8EAED)

private const val ACCENT_BAR_WIDTH_FRACTION = 0.55f

/**
 * Orthogonal colour palette preview cards (#40): Warm Paper, Graphite, and Dynamic (Material You).
 * Selecting a palette updates [AppPrefs.colorPalette] + [AppPrefs.dynamicColour] without
 * overwriting [AppPrefs.nightMode], so palette and dark-mode policy remain independent.
 */
@Composable
internal fun ThemePreviewRow(app: AppPrefs, actions: SettingsActions) {
    val activePalette = if (app.dynamicColour) ColorPalette.DYNAMIC else app.colorPalette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PaletteOption.entries.forEach { option ->
            ThemePreviewCard(
                option = option,
                selected = activePalette == option.palette,
                onClick = { actions.onColorPalette(option.palette) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

private enum class PaletteOption(
    val palette: ColorPalette,
    @param:StringRes val labelRes: Int,
    val bg: Color,
    val card: Color,
    val accent: Color,
    val ink: Color,
) {
    WARM_PAPER(
        palette = ColorPalette.WARM_PAPER,
        labelRes = R.string.settings_theme_warm_paper,
        bg = WarmPaperBg,
        card = WarmPaperCard,
        accent = WarmPaperAccent,
        ink = WarmPaperInk,
    ),
    GRAPHITE(
        palette = ColorPalette.GRAPHITE,
        labelRes = R.string.settings_theme_graphite_dark,
        bg = GraphiteBg,
        card = GraphiteCard,
        accent = GraphiteAccent,
        ink = GraphiteInk,
    ),
    DYNAMIC(
        palette = ColorPalette.DYNAMIC,
        labelRes = R.string.settings_theme_dynamic_palette,
        bg = DynamicBg,
        card = DynamicCard,
        accent = DynamicAccent,
        ink = DynamicInk,
    ),
}

@Composable
private fun ThemePreviewCard(
    option: PaletteOption,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val glass = LocalInkGlass.current
    val borderColor = if (selected) glass.accentIce else glass.cardBorder
    val borderWidth = if (selected) 2.dp else 1.dp
    val shape = RoundedCornerShape(InkRadius.Control)
    Surface(
        modifier = modifier
            .clip(shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = shape,
        color = option.bg,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(28.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(option.card),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(5.dp)
                        .fillMaxWidth(ACCENT_BAR_WIDTH_FRACTION)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(option.accent),
                )
            }
            Text(
                text = stringResource(option.labelRes),
                style = MaterialTheme.typography.labelMedium,
                color = option.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
