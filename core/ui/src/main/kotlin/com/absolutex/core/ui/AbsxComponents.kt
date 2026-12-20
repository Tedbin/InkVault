package com.absolutex.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Semantic micro-signal states admitted by Ink Editorial OLED v2. */
enum class AbsxSignalKind {
    ONLINE,
    CACHING,
    OFFLINE_READY,
    WARNING,
    ALARM,
}

fun AbsxSignalKind.color(): Color = when (this) {
    AbsxSignalKind.ONLINE -> Ink.SignalOnline
    AbsxSignalKind.CACHING -> Ink.SignalCaching
    AbsxSignalKind.OFFLINE_READY -> Ink.SignalOfflineReady
    AbsxSignalKind.WARNING -> Ink.SignalWarning
    AbsxSignalKind.ALARM -> Ink.Alarm
}

/** Returns a copy of this [TextStyle] with OpenType tabular numerals (`tnum`) enabled. */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = Ink.TabularNumbers)

/** Restrained `<= 8dp` semantic status dot; callers provide an accessible [description] when standalone. */
@Composable
fun AbsxSignalDot(
    kind: AbsxSignalKind,
    modifier: Modifier = Modifier,
    description: String? = null,
) {
    Box(
        modifier = modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(kind.color())
            .then(
                if (description != null) {
                    Modifier.semantics { contentDescription = description }
                } else {
                    Modifier
                },
            ),
    )
}

/** Low-contrast dark OLED shimmer surface (`#141414 <-> #1F1F1F`). */
@Composable
fun AbsxShimmerPlaceholder(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.background(
            Brush.linearGradient(listOf(Ink.ShimmerBase, Ink.ShimmerHighlight, Ink.ShimmerBase)),
        ),
    )
}

/**
 * High-opacity true-black pill (`#E6000000` + `1dp Hairline`, zero real-time blur) showing
 * tabular transfer speed & prefetch buffer depth in the 120 Hz reader chrome.
 */
@Composable
fun AbsxNetworkRatePill(
    label: String,
    signal: AbsxSignalKind = AbsxSignalKind.CACHING,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = Ink.ScrimSolid,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, Ink.Hairline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AbsxSignalDot(kind = signal)
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = Ink.Paper,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Unified 2:3 editorial cover card shared between `:feature:library` and `:feature:remote`.
 * Covers subscribe independently inside [coverContent] so one cover landing never recomposes a grid.
 */
@Composable
fun AbsxBookCard(
    title: String,
    subtitle: String? = null,
    formatBadge: String? = null,
    progressFraction: Float? = null,
    signal: AbsxSignalKind? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    coverContent: @Composable BoxScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(bottom = 4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(10.dp))
                .background(Ink.Panel)
                .border(1.dp, Ink.Hairline, RoundedCornerShape(10.dp)),
        ) {
            coverContent()

            if (!formatBadge.isNullOrBlank()) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                    color = Ink.ScrimSolid,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, Ink.Hairline),
                ) {
                    Text(
                        text = formatBadge,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = Ink.Paper,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        maxLines = 1,
                    )
                }
            }

            if (signal != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp),
                    color = Ink.ScrimSolid,
                    shape = CircleShape,
                    border = BorderStroke(1.dp, Ink.Hairline),
                ) {
                    Box(modifier = Modifier.padding(4.dp)) {
                        AbsxSignalDot(kind = signal)
                    }
                }
            }

            if (progressFraction != null && progressFraction > 0f) {
                val clamped = progressFraction.coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(Ink.ScrimSolid),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(clamped)
                            .height(2.dp)
                            .background(Ink.Accent),
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Unified list row with guaranteed `>= 48dp` touch target and tabular metadata. */
@Composable
fun AbsxBookRow(
    title: String,
    meta: String? = null,
    signal: AbsxSignalKind? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: @Composable (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick),
        color = Ink.Panel,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Ink.Hairline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            leading?.invoke()
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (signal != null) {
                        AbsxSignalDot(kind = signal)
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!meta.isNullOrBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            trailing?.invoke()
        }
    }
}

/** Unified folder card with `>= 48dp` hit target and `1dp Hairline` framing. */
@Composable
fun AbsxFolderCard(
    name: String,
    meta: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: @Composable (() -> Unit)? = null,
) {
    AbsxBookRow(
        title = name,
        meta = meta,
        onClick = onClick,
        modifier = modifier,
        leading = leading,
    )
}

/** Data model for one item in [AbsxHeroContinueCarousel]. */
data class AbsxHeroItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val progressFraction: Float,
    val glowColor: Color = Ink.Accent,
    val signal: AbsxSignalKind? = null,
)

/**
 * Immersive continue-reading hero carousel with static deterministic Ambient Cover Glow
 * (`alpha = 0.16` radial wash feathered into `#000000`).
 */
@Composable
fun AbsxHeroContinueCarousel(
    items: List<AbsxHeroItem>,
    onItemClick: (AbsxHeroItem) -> Unit,
    modifier: Modifier = Modifier,
    coverContent: @Composable BoxScope.(AbsxHeroItem) -> Unit,
) {
    if (items.isEmpty()) return
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(items, key = { it.id }) { item ->
            val shape = RoundedCornerShape(14.dp)
            Box(
                modifier = Modifier
                    .width(292.dp)
                    .heightIn(min = 128.dp)
                    .clip(shape)
                    .background(Ink.Panel)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                item.glowColor.copy(alpha = Ink.AmbientGlowAlpha),
                                Ink.Black.copy(alpha = 0f),
                            ),
                        ),
                    )
                    .border(1.dp, Ink.Hairline, shape)
                    .clickable { onItemClick(item) }
                    .padding(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .width(68.dp)
                            .aspectRatio(2f / 3f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Ink.PanelRaised)
                            .border(1.dp, Ink.Hairline, RoundedCornerShape(8.dp)),
                    ) {
                        coverContent(item)
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (item.signal != null) {
                                AbsxSignalDot(kind = item.signal)
                            }
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = Ink.Paper,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = Ink.PaperDim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Ink.PanelHigh),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(item.progressFraction.coerceIn(0f, 1f))
                                    .height(3.dp)
                                    .background(Ink.Accent),
                            )
                        }
                    }
                }
            }
        }
    }
}
