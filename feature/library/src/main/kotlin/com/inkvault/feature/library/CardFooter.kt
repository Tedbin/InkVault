package com.inkvault.feature.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.data.FOLDER_FORMAT
import com.inkvault.core.ui.tabular

/**
 * Poster-first caption under a cover: crisp 1–2 line title and a single lightweight metadata line
 * (`36% · PDF` or `Finished · ZIP`), eliminating heavy black format pills and noisy dates.
 */
@Composable
internal fun CardFooter(book: LibraryBookUi, compact: Boolean) {
    val primaryMeta = book.progressLabel() ?: book.sizeLabel()
    val formatTag = when {
        book.format.isEmpty() -> null
        book.format == FOLDER_FORMAT -> stringResource(R.string.library_format_folder)
        else -> book.format.substringBefore('-').uppercase()
    }
    val subtitle = if (!compact && formatTag != null) {
        stringResource(R.string.library_hero_subtitle, primaryMeta, formatTag)
    } else {
        primaryMeta
    }
    Column(
        Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            book.displayName,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = if (compact) 1 else 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** From this many columns a card drops its format tag and keeps one line of title. */
internal const val COMPACT_FROM = 3

/** From this many columns a card is its cover alone. */
internal const val COVERS_ONLY_FROM = 4
