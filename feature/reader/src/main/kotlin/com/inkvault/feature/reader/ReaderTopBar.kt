package com.inkvault.feature.reader

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.Ink
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.tabular

private val READER_TOP_BAR_HEIGHT = 56.dp
private val LightReaderScrimTop = Color(0xF5FFFFFF)
private val LightReaderScrimMid = Color(0xD8FFFFFF)

/**
 * Remembers the last non-zero status bar top inset so [ReaderTopBar] does not jump vertically
 * while system status bars animate in/out during chrome toggle (#25).
 */
@Composable
internal fun rememberStableStatusBarTop(): Dp {
    val liveTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    var stableTop by remember { mutableStateOf(liveTop) }
    if (liveTop > 0.dp) {
        stableTop = liveTop
    }
    return stableTop
}

/**
 * Dark-room editorial reader top bar (UI Spec §4.4):
 * vertical black gradient scrim (`#D1000000` -> Transparent) so chrome stays glare-free even in
 * light theme, with back button, title + tabular page subtitle, favourite, GPU enhance, settings.
 */
@Composable
@Suppress("LongMethod")
internal fun ReaderTopBar(
    title: String,
    onSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    bookId: String = "",
    showEnhance: Boolean = false,
    enhanceEnabled: Boolean = false,
    onBack: (() -> Unit)? = null,
    onTocClick: (() -> Unit)? = null,
    hasToc: Boolean = false,
    onSearchClick: (() -> Unit)? = null,
    onAddToLibrary: (() -> Unit)? = null,
    forceDarkChrome: Boolean = false,
) {
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val topInset = rememberStableStatusBarTop()
    val glass = LocalInkGlass.current
    val darkChrome = glass.isDark || forceDarkChrome
    val primaryInk = if (darkChrome) Color.White else MaterialTheme.colorScheme.onSurface
    val secondaryInk = if (darkChrome) {
        Color.White.copy(alpha = 0.78f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val accentInk = if (darkChrome) Ink.Accent else glass.accentIce
    val scrimBrush = remember(darkChrome) {
        if (darkChrome) {
            Brush.verticalGradient(
                colors = listOf(Ink.ReaderScrimTop, Ink.ReaderScrimTop.copy(alpha = 0.55f), Color.Transparent),
            )
        } else {
            Brush.verticalGradient(
                colors = listOf(LightReaderScrimTop, LightReaderScrimMid, Color.Transparent),
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(scrimBrush)
            .padding(top = topInset),
    ) {
        CompositionLocalProvider(LocalContentColor provides primaryInk) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(READER_TOP_BAR_HEIGHT)
                    .padding(horizontal = 4.dp),
            ) {
                IconButton(onClick = { onBack?.invoke() ?: backDispatcher?.onBackPressed() }) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.reader_close),
                        tint = primaryInk,
                    )
                }
                ReaderTopBarTitle(
                    title = title,
                    subtitle = subtitle,
                    primaryInk = primaryInk,
                    secondaryInk = secondaryInk,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                )
                onTocClick?.let { tocAction ->
                    IconButton(onClick = tocAction) {
                        Icon(
                            Icons.AutoMirrored.Outlined.List,
                            contentDescription = stringResource(R.string.reader_contents),
                            tint = if (hasToc) accentInk else secondaryInk,
                        )
                    }
                }
                onSearchClick?.let { searchAction ->
                    IconButton(onClick = searchAction) {
                        Icon(
                            Icons.Outlined.Search,
                            contentDescription = stringResource(R.string.reader_pdf_search),
                            tint = primaryInk,
                        )
                    }
                }
                FavouriteButton(bookId, onAddToLibrary = onAddToLibrary)
                if (showEnhance) EnhanceButton(initialEnabled = enhanceEnabled)
                onSettings?.let {
                    IconButton(onClick = it) {
                        Icon(
                            Icons.Outlined.Settings,
                            contentDescription = stringResource(R.string.reader_settings),
                            tint = primaryInk,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderTopBarTitle(
    title: String,
    subtitle: String?,
    primaryInk: Color,
    secondaryInk: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = primaryInk,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!subtitle.isNullOrEmpty()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = secondaryInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
