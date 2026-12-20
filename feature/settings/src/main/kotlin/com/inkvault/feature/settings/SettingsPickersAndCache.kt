package com.inkvault.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.A11y
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private val CACHE_DIRS = listOf("covers", "thumbs", "thumbnails")
private const val BYTES_PER_KIB = 1024.0

/**
 * Compact picker row showing the current choice and opening an M3 AlertDialog on tap.
 * Replaces long flat radio lists so settings groups stay scannable and titled.
 */
@Composable
fun <T> PickerSettingRow(
    titleRes: Int,
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    labelRes: (T) -> Int,
    modifier: Modifier = Modifier,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(titleRes)
    val currentLabel = stringResource(labelRes(selected))
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(currentLabel) },
        trailingContent = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = A11y.MinTouchTarget)
            .clickable(role = Role.Button) { open = true },
    )
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column {
                    options.forEach { option ->
                        RadioSettingRow(
                            titleRes = labelRes(option),
                            selected = option == selected,
                            onClick = {
                                onSelect(option)
                                open = false
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { open = false }) {
                    Text(stringResource(R.string.settings_picker_close))
                }
            },
        )
    }
}

/** Disk cache size indicator and one-tap clear action for covers & page thumbnails. */
@Composable
fun StorageCacheRow(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cacheBytes by remember { mutableLongStateOf(0L) }
    var cleared by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        cacheBytes = withContext(Dispatchers.IO) { computeCacheBytes(context.cacheDir) }
    }
    val summary = if (cleared && cacheBytes == 0L) {
        stringResource(R.string.settings_storage_cache_cleared)
    } else {
        stringResource(R.string.settings_storage_cache_summary, formatCacheBytes(cacheBytes))
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = A11y.MinTouchTarget)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.settings_storage_cache_title),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(
            onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { clearDiskCaches(context.cacheDir) }
                    cacheBytes = withContext(Dispatchers.IO) { computeCacheBytes(context.cacheDir) }
                    cleared = true
                }
            },
            enabled = cacheBytes > 0L,
            modifier = Modifier.defaultMinSize(minHeight = A11y.MinTouchTarget),
        ) {
            Text(stringResource(R.string.settings_storage_cache_clear))
        }
    }
}

private fun computeCacheBytes(cacheDir: File): Long {
    var total = 0L
    for (name in CACHE_DIRS) {
        val dir = File(cacheDir, name)
        if (dir.exists()) {
            dir.walkTopDown().filter(File::isFile).forEach { total += it.length() }
        }
    }
    return total
}

private fun clearDiskCaches(cacheDir: File) {
    for (name in CACHE_DIRS) {
        val dir = File(cacheDir, name)
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }
}

internal fun formatCacheBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val kb = bytes / BYTES_PER_KIB
    if (kb < BYTES_PER_KIB) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / BYTES_PER_KIB
    if (mb < BYTES_PER_KIB) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / BYTES_PER_KIB)
}
