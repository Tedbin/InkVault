package com.inkvault.feature.reader

/** Fraction of a book at which Wi-Fi next-volume prefetch activates (final 20%). */
internal const val NEXT_VOLUME_PREFETCH_THRESHOLD = 0.80f

/**
 * Pure policy for deciding when to pre-cache the next volume in a series while reading (#43).
 *
 * Triggers only when the user opted into Wi-Fi prefetching, the device is currently on an
 * unmetered Wi-Fi link, a next volume exists, and the reader has reached the final 20% of the
 * current book.
 */
internal fun shouldTriggerNextVolumePrefetch(
    currentPage: Int,
    pageCount: Int,
    wifiPrefetchEnabled: Boolean,
    isOnWifi: Boolean,
    hasNextVolume: Boolean,
): Boolean {
    if (!wifiPrefetchEnabled || !isOnWifi) return false
    if (!hasNextVolume || pageCount <= 0) return false
    val progress = (currentPage + 1).coerceIn(0, pageCount).toFloat() / pageCount.toFloat()
    return progress >= NEXT_VOLUME_PREFETCH_THRESHOLD
}
