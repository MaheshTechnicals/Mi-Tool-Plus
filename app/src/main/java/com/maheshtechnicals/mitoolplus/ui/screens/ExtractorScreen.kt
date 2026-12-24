package com.maheshtechnicals.mitoolplus.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.data.model.ExtractorFilter
import com.maheshtechnicals.mitoolplus.data.model.ExtractorSourceTab
import com.maheshtechnicals.mitoolplus.data.model.ExtractorState
import com.maheshtechnicals.mitoolplus.data.model.RemoteArchiveInfo
import com.maheshtechnicals.mitoolplus.data.model.RemotePayloadPartition
import com.maheshtechnicals.mitoolplus.data.model.RemoteZipEntry
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import kotlin.math.roundToInt

private val BOOT_ROOT_NAMES = setOf(
    "boot", "init_boot", "vendor_boot", "recovery", "dtbo", "vbmeta", "vbmeta_system", "vbmeta_vendor"
)

@Composable
fun ExtractorScreen(
    state: ExtractorState,
    onUrlChange: (String) -> Unit,
    onSearchChange: (String) -> Unit,
    onFilterChange: (ExtractorFilter) -> Unit,
    onTabSelect: (ExtractorSourceTab) -> Unit,
    onInspect: () -> Unit,
    onCancel: () -> Unit,
    onSelectEntry: (String) -> Unit,
    onSelectPartition: (String) -> Unit,
    onExtractToUri: (Uri) -> Unit,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) onExtractToUri(uri)
    }

    val selectedPartition = if (state.activeTab == ExtractorSourceTab.PAYLOAD_PARTITIONS) {
        state.partitions.firstOrNull { it.isSelected }
    } else null
    val selectedEntry = if (state.activeTab == ExtractorSourceTab.ZIP_ENTRIES) {
        state.entries.firstOrNull { it.isSelected }
    } else null

    val filteredPartitions = state.partitions.filter { part ->
        val matchesQuery = state.searchQuery.isBlank() ||
            part.partitionName.contains(state.searchQuery, ignoreCase = true)
        val matchesQuick = when (state.quickFilter) {
            ExtractorFilter.ALL -> true
            ExtractorFilter.BOOT_ROOT -> part.partitionName.lowercase() in BOOT_ROOT_NAMES ||
                part.partitionName.contains("boot", ignoreCase = true)
            ExtractorFilter.IMAGES -> true
        }
        matchesQuery && matchesQuick
    }

    val filteredEntries = state.entries.filter { entry ->
        val base = entry.fileName.substringAfterLast('/')
        val matchesQuery = state.searchQuery.isBlank() ||
            entry.fileName.contains(state.searchQuery, ignoreCase = true)
        val matchesQuick = when (state.quickFilter) {
            ExtractorFilter.ALL -> true
            ExtractorFilter.BOOT_ROOT -> base.removeSuffix(".img").lowercase() in BOOT_ROOT_NAMES ||
                base.contains("boot", ignoreCase = true) ||
                base.contains("vbmeta", ignoreCase = true)
            ExtractorFilter.IMAGES -> base.endsWith(".img", ignoreCase = true)
        }
        matchesQuery && matchesQuick
    }

    val hasAnyResults = state.partitions.isNotEmpty() || state.entries.isNotEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header, inputs and results scroll together, so nothing is squeezed out on short screens and in landscape.
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 4.dp)
        ) {
            item(key = "header") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                    SectionHeader(
                        title = "Remote Firmware Extractor",
                        subtitle = "ZIP64 & payload.bin partition extractor via HTTP Range"
                    )
                }
            }
            item(key = "status") {
                StatusBanner(
                    message = state.errorMessage ?: state.statusMessage,
                    isError = state.errorMessage != null
                )
            }
            if (state.lastExtractedSummary != null && !state.isExtracting) {
                item(key = "summary") {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = StatusSuccess.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, StatusSuccess.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.Rounded.Verified, contentDescription = null, tint = StatusSuccess, modifier = Modifier.size(20.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = state.lastExtractedSummary,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = StatusSuccess
                                )
                                Text(
                                    text = "Ready to patch in Magisk / KernelSU or flash via Mi Flash",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
            item(key = "input") {
                // URL Input + Paste/Clear + Inspect / Cancel
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = state.romUrl,
                            onValueChange = onUrlChange,
                            label = { Text("Remote Firmware ZIP or payload.bin URL") },
                            placeholder = { Text("https://bigota.d.miui.com/.../rom.zip") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(
                                onGo = {
                                    keyboardController?.hide()
                                    onInspect()
                                }
                            ),
                            trailingIcon = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                                            if (clip.isNotBlank()) {
                                                onUrlChange(clip)
                                            } else {
                                                onShowMessage("Clipboard is empty")
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste URL", tint = MiCyan)
                                    }
                                    if (state.romUrl.isNotEmpty()) {
                                        IconButton(onClick = { onUrlChange("") }) {
                                            Icon(Icons.Rounded.Clear, contentDescription = "Clear URL")
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    keyboardController?.hide()
                                    onInspect()
                                },
                                enabled = !state.isInspecting && !state.isExtracting,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                            ) {
                                if (state.isInspecting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                } else {
                                    Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(if (state.isInspecting) "Inspecting..." else "Inspect Remote ROM", maxLines = 1)
                            }

                            if (state.isInspecting || state.isExtracting) {
                                OutlinedButton(
                                    onClick = onCancel,
                                    modifier = Modifier.height(44.dp),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Cancel", modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Cancel")
                                }
                            }
                        }
                    }
                }
            }
            if (state.archiveInfo != null) {
                item(key = "telemetry") { ArchiveTelemetryStrip(info = state.archiveInfo) }
            }
            if (hasAnyResults) {
                item(key = "controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // Switch between OTA payload.bin partitions and raw ZIP entries when both exist
                        if (state.partitions.isNotEmpty() && state.entries.isNotEmpty()) {
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                SegmentedButton(
                                    selected = state.activeTab == ExtractorSourceTab.PAYLOAD_PARTITIONS,
                                    onClick = { onTabSelect(ExtractorSourceTab.PAYLOAD_PARTITIONS) },
                                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                                    icon = { Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                ) {
                                    Text("OTA Partitions (${state.partitions.size})", maxLines = 1)
                                }
                                SegmentedButton(
                                    selected = state.activeTab == ExtractorSourceTab.ZIP_ENTRIES,
                                    onClick = { onTabSelect(ExtractorSourceTab.ZIP_ENTRIES) },
                                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                                    icon = { Icon(Icons.Rounded.Archive, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                ) {
                                    Text("ZIP Files (${state.entries.size})", maxLines = 1)
                                }
                            }
                        }

                        // Search bar + Quick Filter chips
                        OutlinedTextField(
                            value = state.searchQuery,
                            onValueChange = onSearchChange,
                            leadingIcon = { Icon(Icons.Rounded.FilterList, contentDescription = null) },
                            placeholder = {
                                Text(
                                    if (state.activeTab == ExtractorSourceTab.PAYLOAD_PARTITIONS) {
                                        "Filter (boot, init_boot, vbmeta)"
                                    } else {
                                        "Filter (boot.img, payload.bin)"
                                    }
                                )
                            },
                            singleLine = true,
                            trailingIcon = {
                                if (state.searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { onSearchChange("") }) {
                                        Icon(Icons.Rounded.Clear, contentDescription = "Clear filter")
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ExtractorFilter.entries.forEach { filter ->
                                FilterChip(
                                    selected = state.quickFilter == filter,
                                    onClick = { onFilterChange(filter) },
                                    label = { Text(filter.label) }
                                )
                            }
                        }
                    }
                }
                if (state.activeTab == ExtractorSourceTab.PAYLOAD_PARTITIONS) {
                    items(filteredPartitions, key = { "part_${it.partitionName}" }) { partition ->
                        PayloadPartitionCard(
                            partition = partition,
                            enabled = !state.isExtracting,
                            onClick = {
                                keyboardController?.hide()
                                onSelectPartition(partition.partitionName)
                            }
                        )
                    }
                } else {
                    items(filteredEntries, key = { "zip_${it.fileName}" }) { entry ->
                        ZipEntryCard(
                            entry = entry,
                            enabled = !state.isExtracting,
                            onClick = {
                                keyboardController?.hide()
                                onSelectEntry(entry.fileName)
                            }
                        )
                    }
                }
            } else {
                item(key = "guide") {
                    // Guide Card when no archive is loaded yet
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Supported Remote Formats", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "• HyperOS & MIUI Recovery .zip (ZIP32 & ZIP64 >4 GB)\n" +
                                    "• Auto-parses OTA payload.bin (REPLACE, ZSTD, XZ, BZIP2, ZERO)\n" +
                                    "• Direct payload.bin URLs & zipped Fastboot ROM archives\n" +
                                    "• Downloads only the selected image bytes and verifies them (SHA-256 / CRC-32)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (state.isExtracting) {
            val pct = (state.extractProgress * 100f).roundToInt().coerceIn(0, 100)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Streaming chunks over HTTP Range...", style = MaterialTheme.typography.labelMedium, color = MiCyan)
                    Text("$pct%", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                }
                LinearProgressIndicator(
                    progress = { state.extractProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(50))
                )
            }
        }

        if (hasAnyResults) {
            val extractLabel = when {
                selectedPartition != null -> "Extract ${selectedPartition.partitionName}.img (${FormatUtils.formatBytes(selectedPartition.sizeBytes)})"
                selectedEntry != null -> "Extract ${selectedEntry.fileName.substringAfterLast('/')} (${FormatUtils.formatBytes(selectedEntry.uncompressedSize)})"
                else -> "Select a Partition or File to Extract"
            }
            val extractFileName = when {
                selectedPartition != null -> "${selectedPartition.partitionName}.img"
                selectedEntry != null -> selectedEntry.fileName.substringAfterLast('/')
                else -> "extracted.img"
            }
            val canExtract = when {
                state.isExtracting -> false
                selectedPartition != null -> !selectedPartition.isDeltaOnly
                selectedEntry != null -> true
                else -> false
            }

            Button(
                onClick = {
                    keyboardController?.hide()
                    saveLauncher.launch(extractFileName)
                },
                enabled = canExtract,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
            ) {
                Icon(Icons.Rounded.Download, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(extractLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ArchiveTelemetryStrip(info: RemoteArchiveInfo) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = FormatUtils.formatBytes(info.archiveSizeBytes),
                style = MaterialTheme.typography.labelLarge,
                color = MiCyan
            )
            Text(
                text = if (info.zipEntryCount == 0 && info.hasPayloadBin) "Payload v2"
                else if (info.isZip64) "ZIP64"
                else "ZIP32",
                style = MaterialTheme.typography.labelMedium
            )
            // Nothing is known about the payload when its manifest could not be read.
            if (info.hasPayloadBin && info.partitionCount > 0) {
                Text(
                    text = if (info.payloadMinorVersion == 0) "Full OTA" else "Delta OTA v${info.payloadMinorVersion}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (info.payloadMinorVersion == 0) StatusSuccess else StatusWarning
                )
            }
            if (info.securityPatchLevel.isNotBlank()) {
                Text(
                    text = "Patch ${info.securityPatchLevel}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = "HTTP Range ✓",
                style = MaterialTheme.typography.labelMedium,
                color = StatusSuccess
            )
        }
    }
}

@Composable
private fun PayloadPartitionCard(
    partition: RemotePayloadPartition,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val borderColor = when {
        partition.isSelected -> MiOrange
        partition.isDeltaOnly -> StatusWarning.copy(alpha = 0.5f)
        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            RadioButton(selected = partition.isSelected, onClick = if (enabled) onClick else null)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "${partition.partitionName}.img",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (partition.isDeltaOnly) StatusWarning.copy(alpha = 0.16f) else MiCyan.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = partition.operationSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (partition.isDeltaOnly) StatusWarning else MiCyan,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = "Image: ${FormatUtils.formatBytes(partition.sizeBytes)} • Download: ${FormatUtils.formatBytes(partition.compressedSizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (partition.sha256Hex.isNotBlank()) {
                    Text(
                        text = "SHA-256: ${partition.sha256Hex.take(16)}…",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (partition.isSelected) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MiOrange, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ZipEntryCard(
    entry: RemoteZipEntry,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (entry.isSelected) MiOrange else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
        )
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            RadioButton(selected = entry.isSelected, onClick = if (enabled) onClick else null)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entry.fileName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Size: ${FormatUtils.formatBytes(entry.uncompressedSize)} • Compressed: ${FormatUtils.formatBytes(entry.compressedSize)} • ${
                        when (entry.compressionMethod) {
                            0 -> "STORED"
                            8 -> "DEFLATED"
                            else -> "METHOD ${entry.compressionMethod}"
                        }
                    }",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
