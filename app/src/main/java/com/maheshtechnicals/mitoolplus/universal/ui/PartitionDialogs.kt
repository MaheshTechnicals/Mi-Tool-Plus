package com.maheshtechnicals.mitoolplus.universal.ui

import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.maheshtechnicals.mitoolplus.universal.script.ExecutionProgress
import com.maheshtechnicals.mitoolplus.universal.script.ExtractedPartitionItem
import com.maheshtechnicals.mitoolplus.universal.script.FlashScriptParser
import com.maheshtechnicals.mitoolplus.universal.script.FlashTask
import com.maheshtechnicals.mitoolplus.universal.script.FlashingPhase
import com.maheshtechnicals.mitoolplus.universal.script.TaskStatus
import com.maheshtechnicals.mitoolplus.universal.script.TaskType
import com.maheshtechnicals.mitoolplus.universal.script.ZipPartitionEntry
import com.maheshtechnicals.mitoolplus.universal.script.ZipPartitionOrigin
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow

@Composable
fun ZipPartitionExtractorDialog(
    archiveName: String,
    isInspecting: Boolean,
    partitions: List<ZipPartitionEntry>,
    errorMessage: String?,
    outputFolderLabel: String,
    isCustomOutputFolder: Boolean,
    saveToStorage: Boolean,
    onSaveToStorageChange: (Boolean) -> Unit,
    formatBytes: (Long) -> String,
    onDismiss: () -> Unit,
    onChooseOutputFolder: () -> Unit,
    onResetOutputFolder: () -> Unit,
    onExtractSelected: (List<ZipPartitionEntry>) -> Unit
) {
    var selectedIds by remember(partitions) { mutableStateOf<Set<String>>(emptySet()) }
    var searchQuery by remember(partitions) { mutableStateOf("") }
    var selectedCategory by remember(partitions) { mutableStateOf("All") }

    val rootPresetIds = remember(partitions) {
        partitions.filter { entry ->
            val stem = FlashScriptParser.normalizePartitionStem(entry.name)
            stem == "boot" || stem == "init_boot"
        }.map { it.id }.toSet()
    }

    val categories = remember(partitions) {
        buildList {
            add("All" to "All (${partitions.size})")
            listOf("Core", "VBMeta", "Firmware", "Logical", "Super Wipe", "Extra").forEach { cat ->
                val count = partitions.count { it.category == cat }
                if (count > 0) add(cat to "$cat ($count)")
            }
        }
    }

    val filtered = remember(partitions, selectedCategory, searchQuery) {
        val q = searchQuery.trim().lowercase(Locale.US)
        partitions.filter { entry ->
            val catOk = selectedCategory == "All" || entry.category == selectedCategory
            val qOk = q.isEmpty() ||
                entry.name.lowercase(Locale.US).contains(q) ||
                entry.outputFileName.lowercase(Locale.US).contains(q)
            catOk && qOk
        }
    }

    val selectedEntries = remember(partitions, selectedIds) {
        partitions.filter { it.id in selectedIds }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(if (isCrampedWindow()) 1f else 0.88f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            val cramped = isCrampedWindow()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (cramped) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // In a cramped window everything scrolls and the list gets a fixed height, so no button is cut off.
                val listArea = if (cramped) Modifier.height(220.dp) else Modifier.weight(1f)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Extract Partition Images", style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = archiveName.ifBlank { "ROM Archive" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MiCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }

                // Save vs. use-only choice (issue #3): temporary images never touch Downloads.
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.clickable { onSaveToStorageChange(!saveToStorage) }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = saveToStorage, onCheckedChange = onSaveToStorageChange)
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Save extracted images to storage", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (saveToStorage) "Images are kept in the folder below."
                                else "Use only: images stay in app storage for flashing and are not saved to Downloads.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // Output folder bar
                if (saveToStorage) Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Output Folder", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                text = outputFolderLabel,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row {
                            if (isCustomOutputFolder) {
                                TextButton(onClick = onResetOutputFolder) { Text("Reset") }
                            }
                            TextButton(onClick = onChooseOutputFolder) { Text("Change") }
                        }
                    }
                }

                when {
                    isInspecting -> {
                        Box(modifier = listArea.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator()
                                Text("Inspecting ZIP / payload.bin entries...")
                            }
                        }
                    }

                    !errorMessage.isNullOrBlank() -> {
                        Box(modifier = listArea.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(errorMessage, color = StatusDanger, style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    else -> {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Search partitions (boot, init_boot, vbmeta...)") },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (rootPresetIds.isNotEmpty()) {
                                AssistChip(
                                    onClick = { selectedIds = rootPresetIds },
                                    label = { Text("Root preset (boot + init_boot)") },
                                    leadingIcon = { Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                )
                            }
                            categories.forEach { (cat, label) ->
                                FilterChip(
                                    selected = selectedCategory == cat,
                                    onClick = { selectedCategory = cat },
                                    label = { Text(label) }
                                )
                            }
                        }

                        LazyColumn(
                            modifier = listArea.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(filtered, key = { it.id }) { entry ->
                                val isSelected = entry.id in selectedIds
                                val originLabel = if (entry.origin == ZipPartitionOrigin.PAYLOAD_BIN) "payload.bin" else "ZIP entry"
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            selectedIds = if (isSelected) selectedIds - entry.id else selectedIds + entry.id
                                        },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isSelected) MiCyan.copy(alpha = 0.14f)
                                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                    border = if (isSelected) BorderStroke(1.dp, MiCyan.copy(alpha = 0.5f)) else null
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Checkbox(
                                            checked = isSelected,
                                            onCheckedChange = { checked ->
                                                selectedIds = if (checked) selectedIds + entry.id else selectedIds - entry.id
                                            }
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = entry.outputFileName,
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${entry.category} • $originLabel • ${formatBytes(entry.sizeBytes)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    selectedIds = if (selectedIds.size == filtered.size && filtered.isNotEmpty()) emptySet()
                                    else filtered.map { it.id }.toSet()
                                },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(if (selectedIds.size == filtered.size && filtered.isNotEmpty()) "Clear" else "Select All")
                            }
                            Button(
                                onClick = { onExtractSelected(selectedEntries) },
                                enabled = selectedEntries.isNotEmpty(),
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                            ) {
                                Text("Extract (${selectedEntries.size})")
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtractedPartitionsDialog(
    romTitle: String,
    extractedPartitions: List<ExtractedPartitionItem>,
    plannedTasks: List<FlashTask>,
    selectedSlotLabel: String,
    formatBytes: (Long) -> String,
    onSkipChanged: (ExtractedPartitionItem) -> Unit,
    onDismiss: () -> Unit
) {
    var activeTab by remember { mutableIntStateOf(0) }
    var selectedFilter by remember { mutableStateOf("All") }

    val filterOptions = remember(extractedPartitions) {
        val blCount = extractedPartitions.count { !it.isFastbootd }
        val fdCount = extractedPartitions.count { it.isFastbootd }
        buildList {
            add("All" to "All (${extractedPartitions.size})")
            add("Bootloader" to "Bootloader ($blCount)")
            add("FastbootD" to "FastbootD ($fdCount)")
        }
    }

    val filtered = remember(extractedPartitions, selectedFilter) {
        when (selectedFilter) {
            "Bootloader" -> extractedPartitions.filter { !it.isFastbootd }
            "FastbootD" -> extractedPartitions.filter { it.isFastbootd }
            else -> extractedPartitions
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(if (isCrampedWindow()) 1f else 0.84f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            val cramped = isCrampedWindow()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (cramped) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // In a cramped window everything scrolls and the list gets a fixed height, so no button is cut off.
                val listArea = if (cramped) Modifier.height(220.dp) else Modifier.weight(1f)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("ROM Inspection", style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = "$romTitle • $selectedSlotLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MiCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }

                PrimaryTabRow(selectedTabIndex = activeTab) {
                    Tab(
                        selected = activeTab == 0,
                        onClick = { activeTab = 0 },
                        text = { Text("Images (${extractedPartitions.size})") }
                    )
                    Tab(
                        selected = activeTab == 1,
                        onClick = { activeTab = 1 },
                        text = { Text("Flash Order (${plannedTasks.size})") }
                    )
                }

                if (activeTab == 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        filterOptions.forEach { (key, label) ->
                            FilterChip(
                                selected = selectedFilter == key,
                                onClick = { selectedFilter = key },
                                label = { Text(label) }
                            )
                        }
                    }

                    LazyColumn(
                        modifier = listArea,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(filtered.withIndex().toList(), key = { (index, it) -> "$index:${it.stem}:${it.fileName}" }) { (_, item) ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(item.stem, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = "${item.fileName} • ${formatBytes(item.fileSize)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(
                                            when {
                                                item.isExcluded -> "Skipped"
                                                !item.isIncludedInFlashPlan && plannedTasks.isNotEmpty() -> "Not flashed"
                                                item.isFastbootd -> "FastbootD"
                                                else -> "Bootloader"
                                            },
                                            style = MaterialTheme.typography.labelSmall)
                                        if (item.stem != "super_empty" && (item.isIncludedInFlashPlan || item.isExcluded)) {
                                            Row(verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text("Skip", style = MaterialTheme.typography.labelSmall)
                                                Switch(checked = item.isExcluded, onCheckedChange = { onSkipChanged(item) })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = listArea,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(plannedTasks.size) { index ->
                            val task = plannedTasks[index]
                            val color = when {
                                task.type == TaskType.FLASH && !task.isFilePresent -> StatusDanger
                                task.type == TaskType.REBOOT_FASTBOOT -> MiCyan
                                task.type == TaskType.ERASE || task.type == TaskType.WIPE -> StatusWarning
                                else -> StatusSuccess
                            }
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        text = "${index + 1}.",
                                        fontFamily = FontFamily.Monospace,
                                        color = color,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = task.rawCommandLine,
                                            fontFamily = FontFamily.Monospace,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = color
                                        )
                                        if (task.type == TaskType.FLASH && !task.isFilePresent) {
                                            Text(
                                                text = "Missing file: ${task.fileName}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = StatusDanger
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DestructiveConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    requireAcknowledgeCheck: Boolean = false,
    acknowledgeLabel: String = "I understand this action cannot be undone",
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    var acknowledged by remember(title, message, requireAcknowledgeCheck) { mutableStateOf(!requireAcknowledgeCheck) }

    MiAlertDialog(
        accent = StatusDanger,
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(message, modifier = Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium)
                if (requireAcknowledgeCheck) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { acknowledged = !acknowledged }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = acknowledged, onCheckedChange = { acknowledged = it })
                        Text(acknowledgeLabel, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onDismiss()
                    onConfirm()
                },
                enabled = acknowledged,
                colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
internal fun PlanStepsDialog(
    tasks: List<FlashTask>,
    summary: com.maheshtechnicals.mitoolplus.universal.vm.FlashPlanSummary,
    onDismiss: () -> Unit,
    onReview: (() -> Unit)? = null
) {
    MiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Flash Plan Steps") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val fastbootd = if (summary.needsFastbootd) "yes" else "no"
                Text("${summary.steps} steps • ${summary.destructive} destructive • needs FastbootD: $fastbootd")
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    tasks.forEachIndexed { index, task ->
                        Column {
                            Text("${index + 1}. ${task.displayName}", style = MaterialTheme.typography.titleSmall)
                            val phase = when (task.phase) {
                                FlashingPhase.FIRMWARE_BOOTLOADER -> "Bootloader firmware"
                                FlashingPhase.FASTBOOTD_TRANSITION -> "FastbootD transition"
                                FlashingPhase.LOGICAL_DYNAMIC -> "Logical partitions"
                                FlashingPhase.FINALIZATION -> "Finalization"
                            }
                            val target = listOf(task.partition, task.fileName).filter { it.isNotBlank() }.joinToString(" • ")
                            Text(if (target.isEmpty()) phase else "$phase • $target", style = MaterialTheme.typography.bodySmall)
                            if (task.isDestructive) {
                                Surface(color = StatusDanger.copy(alpha = 0.15f), shape = RoundedCornerShape(8.dp)) {
                                    Text("Destructive", Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        color = StatusDanger, style = MaterialTheme.typography.labelSmall)
                                }
                                Text(task.rawCommandLine, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        dismissButton = if (onReview == null) null else { { TextButton(onClick = onDismiss) { Text("Cancel") } } },
        confirmButton = { TextButton(onClick = onReview ?: onDismiss) {
            Text(if (onReview == null) "Close" else "Continue")
        } }
    )
}

/** One step as it was when the progress last changed; the tasks themselves are mutated in place by the runner. */
private data class TaskRow(val name: String, val status: TaskStatus, val durationMs: Long, val error: String?)

@Composable
fun LiveTaskPipelineDialog(
    tasks: List<FlashTask>,
    progressFlow: StateFlow<ExecutionProgress>,
    onDismiss: () -> Unit
) {
    // Collected here: the task list is the same instance throughout, so it alone never recomposes the dialog (G-24).
    val progress by progressFlow.collectAsState()
    val rows = remember(tasks, progress) { tasks.map { TaskRow(it.displayName, it.status, it.durationMs, it.errorMessage) } }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(if (isCrampedWindow()) 1f else 0.84f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            val cramped = isCrampedWindow()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (cramped) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // In a cramped window everything scrolls and the list gets a fixed height, so no button is cut off.
                val listArea = if (cramped) Modifier.height(220.dp) else Modifier.weight(1f)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Live Flash Pipeline", style = MaterialTheme.typography.titleLarge)
                        val done = rows.count { it.status == TaskStatus.COMPLETED }
                        val failed = rows.count { it.status == TaskStatus.FAILED }
                        val skipped = rows.count { it.status == TaskStatus.SKIPPED }
                        Text(
                            text = "${rows.size} total • $done done • $skipped skipped • $failed failed",
                            style = MaterialTheme.typography.bodySmall,
                            color = MiCyan
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }

                LazyColumn(
                    modifier = listArea,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(rows.size) { idx ->
                        val task = rows[idx]
                        val tint = when (task.status) {
                            TaskStatus.COMPLETED -> StatusSuccess
                            TaskStatus.FAILED -> StatusDanger
                            TaskStatus.RUNNING -> MiOrange
                            TaskStatus.SKIPPED -> StatusWarning
                            TaskStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${idx + 1}.",
                                    fontFamily = FontFamily.Monospace,
                                    color = tint,
                                    fontWeight = FontWeight.Bold
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = task.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val sub = buildString {
                                        append(task.status.name)
                                        if (task.durationMs > 0L) append(" • ${task.durationMs}ms")
                                        if (!task.error.isNullOrBlank()) append(" • ${task.error}")
                                    }
                                    Text(
                                        text = sub,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tint,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
