package com.inkvault.feature.library

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkvault.core.data.ReadingHistory
import com.inkvault.core.stats.activeDays
import com.inkvault.core.stats.currentStreak
import com.inkvault.core.stats.pagesPerDay
import com.inkvault.core.stats.readingTimePerBook
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import com.inkvault.core.ui.GlassSurface
import com.inkvault.core.ui.Ink
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.tabular
import dagger.hilt.android.lifecycle.HiltViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

/**
 * The week at a glance plus 7-day daily bar series and 28-day reading heatmap (#45).
 */
data class WeekStats(
    val pages: Int,
    val streakDays: Int,
    val minutes: Long,
    val dailyPages7d: List<Pair<LocalDate, Int>> = emptyList(),
    val heatmap28d: List<Pair<LocalDate, Int>> = emptyList(),
    val totalPagesWindow: Int = pages,
)

/**
 * Keeps the last computed [WeekStats] in a [StateFlow] scoped to the navigation host so switching
 * back to the History tab paints the stats card on frame 1 with zero vertical layout jump, while
 * silently refreshing in the background.
 */
@HiltViewModel
class ReadingStatsViewModel @Inject constructor(private val history: ReadingHistory) : ViewModel() {
    private val _weekStats = MutableStateFlow<WeekStats?>(null)
    val weekStats: StateFlow<WeekStats?> = _weekStats.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val computed = withContext(Dispatchers.IO) { computeWeekStats() }
            _weekStats.value = computed
        }
    }

    private suspend fun computeWeekStats(): WeekStats? {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val since = today.minusDays(STREAK_LOOKBACK_DAYS).atStartOfDay(zone).toInstant().toEpochMilli()
        val events = runCatching { history.historySince(since) }.getOrDefault(emptyList())
        if (events.isEmpty()) return null
        val byDay = pagesPerDay(events, zone)
        val weekStart = today.minusDays(WEEK_DAYS - 1)
        val pages = byDay.filterKeys { !it.isBefore(weekStart) }.values.sum()
        val weekStartMs = weekStart.atStartOfDay(zone).toInstant().toEpochMilli()
        val thisWeek = events.filter { it.atEpochMs >= weekStartMs }
        val minutes = readingTimePerBook(thisWeek).values.sumOf { it.toMinutes() }
        val daily7d = buildDailySeries(byDay, today, WEEK_DAYS.toInt())
        val heatmap28d = buildDailySeries(byDay, today, HEATMAP_DAYS)
        return WeekStats(
            pages = pages,
            streakDays = currentStreak(activeDays(events, zone), today),
            minutes = minutes,
            dailyPages7d = daily7d,
            heatmap28d = heatmap28d,
            totalPagesWindow = byDay.values.sum(),
        )
    }
}

/** Builds a contiguous [days]-long date series ending on [today], filling zero for inactive days. */
internal fun buildDailySeries(
    byDay: Map<LocalDate, Int>,
    today: LocalDate,
    days: Int,
): List<Pair<LocalDate, Int>> {
    if (days <= 0) return emptyList()
    val start = today.minusDays((days - 1).toLong())
    return (0 until days).map { offset ->
        val day = start.plusDays(offset.toLong())
        day to (byDay[day] ?: 0)
    }
}

/**
 * Three quiet figures over Recent: pages this week, the reading streak, and time read. Tapping
 * drills down into the Reading Analytics dialog with 7-day bar chart and 28-day heatmap (#45).
 */
@Composable
internal fun ReadingStatsRow(modifier: Modifier = Modifier, vm: ReadingStatsViewModel = hiltViewModel()) {
    LaunchedEffect(vm) { vm.refresh() }
    val stats by vm.weekStats.collectAsStateWithLifecycle()
    val week = stats ?: return
    var showAnalytics by remember { mutableStateOf(false) }
    val openDesc = stringResource(R.string.library_analytics_open)

    val glass = LocalInkGlass.current
    GlassSurface(
        shape = RoundedCornerShape(InkRadius.Card),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.Edge)
            .clickable(role = Role.Button) { showAnalytics = true }
            .semantics { contentDescription = openDesc },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp, horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatCell(
                    Icons.Outlined.AutoStories,
                    pluralStringResource(R.plurals.library_stats_pages, week.pages, week.pages),
                    Modifier.weight(1f),
                )
                Box(Modifier.width(1.dp).height(28.dp).background(glass.divider))
                StatCell(
                    Icons.Outlined.LocalFireDepartment,
                    pluralStringResource(R.plurals.library_stats_streak, week.streakDays, week.streakDays),
                    Modifier.weight(1f),
                )
                Box(Modifier.width(1.dp).height(28.dp).background(glass.divider))
                StatCell(
                    Icons.Outlined.Schedule,
                    stringResource(R.string.library_stats_time, week.minutes / MINUTES, week.minutes % MINUTES),
                    Modifier.weight(1f),
                )
            }
            if (week.dailyPages7d.isNotEmpty()) {
                MiniWeeklySparkline(series = week.dailyPages7d)
            }
        }
    }

    if (showAnalytics) {
        ReadingAnalyticsDialog(
            stats = week,
            onDismiss = { showAnalytics = false },
        )
    }
}

@Composable
private fun ReadingAnalyticsDialog(
    stats: WeekStats,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.library_analytics_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Stat(
                        Icons.Outlined.AutoStories,
                        pluralStringResource(R.plurals.library_stats_pages, stats.pages, stats.pages),
                        Modifier.weight(1f),
                    )
                    Stat(
                        Icons.Outlined.LocalFireDepartment,
                        pluralStringResource(R.plurals.library_stats_streak, stats.streakDays, stats.streakDays),
                        Modifier.weight(1f),
                    )
                }
                Text(
                    text = stringResource(R.string.library_analytics_weekly_chart),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                WeeklyBarChart(series = stats.dailyPages7d)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.library_analytics_heatmap_28d),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ReadingHeatmapGrid(series = stats.heatmap28d)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.library_analytics_close))
            }
        },
    )
}

@Composable
private fun WeeklyBarChart(series: List<Pair<LocalDate, Int>>) {
    val maxPages = (series.maxOfOrNull { it.second } ?: 0).coerceAtLeast(1)
    val barColor = Ink.Accent
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(84.dp),
    ) {
        if (series.isEmpty()) return@Canvas
        val slotWidth = size.width / series.size
        val barWidth = (slotWidth * 0.56f).coerceAtLeast(8f)
        val corner = CornerRadius(6f, 6f)
        series.forEachIndexed { idx, (_, pages) ->
            val left = idx * slotWidth + (slotWidth - barWidth) / 2f
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(left, 0f),
                size = Size(barWidth, size.height),
                cornerRadius = corner,
            )
            if (pages > 0) {
                val ratio = (pages.toFloat() / maxPages.toFloat()).coerceIn(0.08f, 1f)
                val barHeight = size.height * ratio
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(left, size.height - barHeight),
                    size = Size(barWidth, barHeight),
                    cornerRadius = corner,
                )
            }
        }
    }
}

@Composable
private fun ReadingHeatmapGrid(series: List<Pair<LocalDate, Int>>) {
    val maxPages = (series.maxOfOrNull { it.second } ?: 0).coerceAtLeast(1)
    val emptyCell = MaterialTheme.colorScheme.surfaceContainerHighest
    val rows = series.chunked(HEATMAP_COLUMNS)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        rows.forEach { weekRow ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                weekRow.forEach { (_, pages) ->
                    val cellColor = if (pages <= 0) {
                        emptyCell
                    } else {
                        val intensity = (pages.toFloat() / maxPages.toFloat()).coerceIn(0.25f, 1f)
                        Ink.Accent.copy(alpha = intensity)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(4.dp))
                            .background(cellColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniWeeklySparkline(series: List<Pair<LocalDate, Int>>) {
    val maxPages = (series.maxOfOrNull { it.second } ?: 0).coerceAtLeast(1)
    val glass = LocalInkGlass.current
    val barColor = glass.accentIce
    val trackColor = glass.progressTrack
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .height(24.dp),
    ) {
        if (series.isEmpty()) return@Canvas
        val slotWidth = size.width / series.size
        val barWidth = (slotWidth * 0.42f).coerceAtLeast(6f)
        val corner = CornerRadius(4f, 4f)
        series.forEachIndexed { idx, (_, pages) ->
            val left = idx * slotWidth + (slotWidth - barWidth) / 2f
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(left, 0f),
                size = Size(barWidth, size.height),
                cornerRadius = corner,
            )
            if (pages > 0) {
                val ratio = (pages.toFloat() / maxPages.toFloat()).coerceIn(0.16f, 1f)
                val barHeight = size.height * ratio
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(left, size.height - barHeight),
                    size = Size(barWidth, barHeight),
                    cornerRadius = corner,
                )
            }
        }
    }
}

@Composable
private fun StatCell(icon: ImageVector, label: String, modifier: Modifier) {
    val glass = LocalInkGlass.current
    Column(
        modifier = modifier.padding(horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = glass.accentIce, modifier = Modifier.size(18.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Stat(icon: ImageVector, label: String, modifier: Modifier) {
    GlassSurface(
        shape = RoundedCornerShape(InkRadius.Control),
        modifier = modifier,
    ) {
        Column(Modifier.padding(Space.Row), verticalArrangement = Arrangement.spacedBy(Space.Tight)) {
            Icon(icon, contentDescription = null, tint = LocalInkGlass.current.accentIce)
            Text(label, style = MaterialTheme.typography.labelLarge.tabular())
        }
    }
}

private const val WEEK_DAYS = 7L
private const val HEATMAP_DAYS = 28
private const val HEATMAP_COLUMNS = 7
private const val STREAK_LOOKBACK_DAYS = 60L
private const val MINUTES = 60
