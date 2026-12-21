package com.maheshtechnicals.mitoolplus.universal.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.universal.script.UnpackItem
import com.maheshtechnicals.mitoolplus.universal.script.UnpackState
import com.maheshtechnicals.mitoolplus.universal.script.ZipExtractionProgress
import java.util.Locale

/**
 * Unpack status for a ROM: overall progress plus one row per partition image (queued / unpacking with its own
 * percentage / done), and an optional Cancel button. Falls back to a single status line when the package does not
 * report a partition list (for example a ZIP of loose images).
 */
@Composable
fun UnpackProgressPanel(
    progress: ZipExtractionProgress,
    formatBytes: (Long) -> String,
    onCancel: (() -> Unit)?,
    modifier: Modifier = Modifier,
    title: String = "Unpacking ROM"
) {
    val animated by animateFloatAsState(
        targetValue = (progress.percent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(140),
        label = "unpackOverall"
    )
    val items = progress.partitions
    val doneCount = if (items.isNotEmpty()) items.count { it.state == UnpackState.DONE } else progress.filesExtracted
    val totalCount = if (items.isNotEmpty()) items.size else progress.totalFiles
    val cancelling = progress.statusMessage.startsWith("Cancelling")

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MiCyan.copy(alpha = 0.35f))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Unarchive, contentDescription = null, tint = MiCyan, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text(
                    "${progress.percent}%",
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    color = MiCyan
                )
            }
            LinearProgressIndicator(
                progress = { animated },
                modifier = Modifier.fillMaxWidth().heightIn(min = 6.dp).clip(RoundedCornerShape(3.dp)),
                color = MiCyan,
                trackColor = MaterialTheme.colorScheme.surface
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = if (totalCount > 0) "$doneCount / $totalCount partitions" else progress.statusMessage.ifBlank { "Reading archive…" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (progress.totalPayloadBytes > 0L) {
                    Text(
                        text = buildString {
                            append(formatBytes(progress.totalBytesExtracted)).append(" / ").append(formatBytes(progress.totalPayloadBytes))
                            if (progress.speedMbPerSec > 0.0) append(String.format(Locale.US, " • %.1f MB/s", progress.speedMbPerSec))
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (items.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items.forEach { UnpackRow(it, formatBytes) }
                }
            } else if (progress.currentFile.isNotBlank()) {
                Text(
                    progress.currentFile,
                    style = MaterialTheme.typography.labelSmall,
                    color = MiCyan,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (onCancel != null) {
                OutlinedButton(
                    onClick = onCancel,
                    enabled = !cancelling,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) { Text(if (cancelling) "Cancelling…" else "Cancel extraction") }
            }
        }
    }
}

@Composable
private fun UnpackRow(item: UnpackItem, formatBytes: (Long) -> String) {
    val accent = when (item.state) {
        UnpackState.DONE -> StatusSuccess
        UnpackState.UNPACKING -> MiOrange
        UnpackState.QUEUED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (item.state == UnpackState.UNPACKING) MiOrange.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (item.state == UnpackState.DONE) Icons.Rounded.CheckCircle else Icons.Rounded.HourglassEmpty,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "${item.name}.img",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (item.state == UnpackState.UNPACKING) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(formatBytes(item.sizeBytes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = when (item.state) {
                        UnpackState.DONE -> "Done"
                        UnpackState.UNPACKING -> "${item.percent}%"
                        UnpackState.QUEUED -> "Queued"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = accent,
                    modifier = Modifier.width(54.dp),
                    maxLines = 1
                )
            }
            if (item.state == UnpackState.UNPACKING) {
                LinearProgressIndicator(
                    progress = { (item.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 3.dp).clip(RoundedCornerShape(2.dp)),
                    color = MiOrange,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }
        }
    }
}

/**
 * Confirmation before a selected file or loaded ROM is removed (issue #3). The optional checkbox lets the caller offer
 * to delete files on disk at the same time.
 */
@Composable
fun ConfirmRemoveDialog(
    title: String,
    message: String,
    onConfirm: (checked: Boolean) -> Unit,
    onDismiss: () -> Unit,
    confirmLabel: String = "Remove",
    checkboxLabel: String? = null,
    checkboxInitial: Boolean = true,
    dismissLabel: String = "Cancel"
) {
    var checked by remember { mutableStateOf(checkboxInitial) }
    MiAlertDialog(
        onDismissRequest = onDismiss,
        accent = StatusDanger,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(message, style = MaterialTheme.typography.bodyMedium)
                if (checkboxLabel != null) {
                    Row(
                        Modifier.fillMaxWidth().clickable { checked = !checked },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { checked = it })
                        Text(checkboxLabel, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(checked) }) { Text(confirmLabel, color = StatusDanger) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } }
    )
}
