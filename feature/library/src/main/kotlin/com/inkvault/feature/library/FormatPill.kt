package com.inkvault.feature.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.inkvault.core.data.FOLDER_FORMAT
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.tabular

/**
 * Lightweight translucent glass format tag paired with the date for detailed list views.
 * Replaces the high-contrast black/white inverted capsule that clashed in light and dark themes.
 */
@Composable
internal fun FormatAndDate(book: LibraryBookUi, modifier: Modifier = Modifier) {
    val glass = LocalInkGlass.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (book.format.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = glass.pillFill,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                border = BorderStroke(InkDefaults.HairlineWidth, glass.cardBorder),
            ) {
                Text(
                    if (book.format == FOLDER_FORMAT) {
                        stringResource(R.string.library_format_folder)
                    } else {
                        stringResource(R.string.library_format_pill, book.format.substringBefore('-').uppercase())
                    },
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
        Text(
            book.dateLabel(),
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
