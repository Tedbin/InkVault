package com.inkvault.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Bilingual-native primary page title (`26sp / 32sp SemiBold`, `-0.02em`), replacing the
 * ASCII-only dot-matrix title across all top-level screens (UI_DESIGN_SPEC §2.3).
 */
@Composable
fun PageTitle(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.headlineMedium,
        color = MaterialTheme.colorScheme.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/**
 * The header every top-level page shares: an optional back button, the [title] (a [PageTitle]),
 * and [actions] at the end.
 *
 * Height is 56dp with 16dp horizontal gutters (UI_DESIGN_SPEC §4.1). The status-bar inset is the
 * caller's to add.
 */
@Composable
fun PageHeader(
    modifier: Modifier = Modifier,
    showDivider: Boolean = false,
    navigation: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    title: @Composable () -> Unit,
) {
    val glass = LocalInkGlass.current
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().height(HEADER_HEIGHT).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            navigation()
            Box(Modifier.weight(1f).padding(end = 8.dp), contentAlignment = Alignment.CenterStart) { title() }
            actions()
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(InkDefaults.HairlineWidth)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, glass.divider, glass.divider, Color.Transparent),
                        ),
                    ),
            )
        }
    }
}

private val HEADER_HEIGHT = 60.dp
