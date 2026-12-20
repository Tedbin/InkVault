package com.inkvault.feature.library

import java.util.Calendar

private const val MILLIS_PER_DAY = 86_400_000L
private const val DAYS_IN_WEEK_WINDOW = 6L

/** Time-range bucket for the Recent tab (#33). */
internal enum class RecencyBucket { TODAY, THIS_WEEK, EARLIER }

/** A non-empty recency section for the Recent tab (#33). */
internal data class RecencyGroup(val bucket: RecencyBucket, val books: List<LibraryBookUi>)

/** The same ongoing comic selection for every library layout, including page-one openings. */
internal fun List<LibraryBookUi>.continueReadingBooks(): List<LibraryBookUi> =
    filter { !it.isBook && it.readState == ReadState.IN_PROGRESS }
        .sortedByDescending { it.lastReadAt ?: 0L }
        .take(CONTINUE_LIMIT)

/** Groups recently read books into Today / This week / Earlier buckets, preserving order within each bucket (#33). */
internal fun List<LibraryBookUi>.groupByRecency(startOfTodayMs: Long): List<RecencyGroup> {
    val startOfWeekMs = startOfTodayMs - DAYS_IN_WEEK_WINDOW * MILLIS_PER_DAY
    val today = mutableListOf<LibraryBookUi>()
    val thisWeek = mutableListOf<LibraryBookUi>()
    val earlier = mutableListOf<LibraryBookUi>()
    for (book in this) {
        val ts = book.lastReadAt ?: 0L
        when {
            ts >= startOfTodayMs -> today += book
            ts >= startOfWeekMs -> thisWeek += book
            else -> earlier += book
        }
    }
    return buildList {
        if (today.isNotEmpty()) add(RecencyGroup(RecencyBucket.TODAY, today))
        if (thisWeek.isNotEmpty()) add(RecencyGroup(RecencyBucket.THIS_WEEK, thisWeek))
        if (earlier.isNotEmpty()) add(RecencyGroup(RecencyBucket.EARLIER, earlier))
    }
}

/** Midnight timestamp in the device's local timezone for today. */
internal fun startOfTodayMillis(): Long = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis
