package com.absolutex.feature.library

import androidx.compose.ui.graphics.Color
import com.absolutex.core.ui.AbsxHeroItem
import com.absolutex.core.ui.AbsxSignalKind
import com.absolutex.source.NaturalOrder

/** Values matching `LibraryBook.sourceType` in `:core:data` Room v10. */
internal const val SOURCE_TYPE_LOCAL = "LOCAL"
internal const val SOURCE_TYPE_SMB = "SMB"

/** Values matching `LibraryBook.offlineStatus` in `:core:data` Room v10. */
internal const val OFFLINE_STATUS_NONE = "NONE"
internal const val OFFLINE_STATUS_DOWNLOADING = "DOWNLOADING"
internal const val OFFLINE_STATUS_READY = "READY"

/**
 * Source filter for the unified hybrid library shelf (`Local + Mounted SMB + Offline`).
 */
internal sealed interface LibrarySourceFilter {
    data object All : LibrarySourceFilter
    data object Local : LibrarySourceFilter
    data class Nas(val serverId: String, val label: String) : LibrarySourceFilter
    data object OfflineReady : LibrarySourceFilter
}

/** Whether [this] book is included by [filter]. */
internal fun LibraryBookUi.matchesSource(filter: LibrarySourceFilter): Boolean = when (filter) {
    LibrarySourceFilter.All -> true
    LibrarySourceFilter.Local -> sourceType.equals(SOURCE_TYPE_LOCAL, ignoreCase = true)
    is LibrarySourceFilter.Nas ->
        sourceType.equals(SOURCE_TYPE_SMB, ignoreCase = true) && serverId == filter.serverId
    LibrarySourceFilter.OfflineReady -> offlineStatus.equals(OFFLINE_STATUS_READY, ignoreCase = true)
}

/** Pure filter projecting the books visible under [filter]. */
internal fun List<LibraryBookUi>.filterBySource(filter: LibrarySourceFilter): List<LibraryBookUi> =
    if (filter == LibrarySourceFilter.All) this else filter { it.matchesSource(filter) }

/**
 * Discovers distinct mounted SMB servers present in this book list.
 *
 * // ponytail: labels derive from serverId until a RemoteServerDao label map is wired into LibraryFeed.
 */
internal fun List<LibraryBookUi>.availableNasFilters(): List<LibrarySourceFilter.Nas> =
    asSequence()
        .filter { it.sourceType.equals(SOURCE_TYPE_SMB, ignoreCase = true) }
        .mapNotNull { it.serverId?.takeIf(String::isNotBlank) }
        .distinct()
        .sortedWith(NaturalOrder)
        .map { id -> LibrarySourceFilter.Nas(serverId = id, label = id) }
        .toList()

/** Semantic micro-signal dot for Ink Editorial OLED v2 cards and hero items. */
internal fun LibraryBookUi.sourceSignal(): AbsxSignalKind? = when {
    offlineStatus.equals(OFFLINE_STATUS_READY, ignoreCase = true) -> AbsxSignalKind.OFFLINE_READY
    offlineStatus.equals(OFFLINE_STATUS_DOWNLOADING, ignoreCase = true) -> AbsxSignalKind.CACHING
    sourceType.equals(SOURCE_TYPE_SMB, ignoreCase = true) -> AbsxSignalKind.ONLINE
    else -> null
}

/**
 * Deterministic ambient cover glow tint used on hero cards so headless screenshot tests remain
 * pixel-identical across platforms without depending on decoded bitmap sampling.
 */
internal fun deterministicGlowColor(seed: String): Color {
    val palette = HERO_GLOW_PALETTE
    val index = (seed.hashCode() and Int.MAX_VALUE) % palette.size
    return palette[index]
}

private val HERO_GLOW_PALETTE = listOf(
    Color(0xFF34D399),
    Color(0xFF60A5FA),
    Color(0xFFA78BFA),
    Color(0xFFFBBF24),
    Color(0xFFEDEDED),
)

/**
 * Pure projection of a mixed Local + SMB continue-reading list into [AbsxHeroItem] entries for
 * [com.absolutex.core.ui.AbsxHeroContinueCarousel].
 *
 * Keeps in-progress books (comics and documents), ordered most-recently-read first, capped at
 * [limit]. Books without a known progress fraction render a `0f` bar rather than a bogus value.
 */
internal fun List<LibraryBookUi>.toHeroItems(
    limit: Int = CONTINUE_LIMIT,
    subtitleOf: (LibraryBookUi) -> String = { book ->
        val pct = book.progressFraction?.let { "${(it * 100).toInt()}%" } ?: ""
        val source = when {
            book.offlineStatus.equals(OFFLINE_STATUS_READY, ignoreCase = true) -> OFFLINE_STATUS_READY
            book.sourceType.equals(SOURCE_TYPE_SMB, ignoreCase = true) -> SOURCE_TYPE_SMB
            else -> SOURCE_TYPE_LOCAL
        }
        if (pct.isEmpty()) source else "$pct · $source"
    },
): List<AbsxHeroItem> =
    asSequence()
        .filter { it.readState == ReadState.IN_PROGRESS }
        .sortedByDescending { it.lastReadAt ?: 0L }
        .take(limit.coerceAtLeast(0))
        .map { book ->
            AbsxHeroItem(
                id = book.path,
                title = book.displayName,
                subtitle = subtitleOf(book),
                progressFraction = (book.progressFraction ?: 0f).coerceIn(0f, 1f),
                glowColor = deterministicGlowColor(book.path),
                signal = book.sourceSignal(),
            )
        }
        .toList()
