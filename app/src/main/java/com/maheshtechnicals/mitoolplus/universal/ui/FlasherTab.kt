package com.maheshtechnicals.mitoolplus.universal.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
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
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import com.maheshtechnicals.mitoolplus.universal.script.FlashExecutionState
import com.maheshtechnicals.mitoolplus.universal.script.FlashScriptParser
import com.maheshtechnicals.mitoolplus.universal.script.TaskType
import com.maheshtechnicals.mitoolplus.universal.vm.PartitionFileOverride
import com.maheshtechnicals.mitoolplus.universal.vm.RomWizardStep
import com.maheshtechnicals.mitoolplus.universal.vm.UniversalViewModel

@Composable
fun FlasherTab(
    viewModel: UniversalViewModel,
    onShowHelp: (UniversalHelpTopic) -> Unit,
    onMessage: (String) -> Unit,
    onStartServiceNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val tasks by viewModel.parsedTasks.collectAsState()
    val extractedPartitions by viewModel.extractedPartitions.collectAsState()
    val isFlashingActive by viewModel.isFlashingActive.collectAsState()
    val flashState by viewModel.flashExecutionState.collectAsState()
    val isZipExtracting by viewModel.isZipExtracting.collectAsState()
    val zipProgress by viewModel.zipProgress.collectAsState()
    val scriptName by viewModel.loadedScriptName.collectAsState()
    val sourceKind by viewModel.loadedSourceKind.collectAsState()
    val isLogExpanded by viewModel.isLogExpanded.collectAsState()
    val wizardStep by viewModel.romWizardStep.collectAsState()
    val selectedSlot by viewModel.selectedRomSlot.collectAsState()
    val wipeDataEnabled by viewModel.wipeDataEnabled.collectAsState()
    val disableVbmetaVerity by viewModel.disableVbmetaVerity.collectAsState()
    val hasVbmeta by viewModel.hasVbmetaPartition.collectAsState()
    val rebootAfterFlash by viewModel.rebootAfterFlash.collectAsState()
    val rebootTarget by viewModel.postFlashRebootTarget.collectAsState()
    val fastbootMode by viewModel.fastbootMode.collectAsState()
    val deviceInfo by viewModel.deviceInfo.collectAsState()
    val overrides by viewModel.partitionOverrides.collectAsState()

    var showRomPicker by remember { mutableStateOf(false) }
    var showInspectedDialog by remember { mutableStateOf(false) }
    var showLiveTasksDialog by remember { mutableStateOf(false) }
    var editingOverride by remember { mutableStateOf<PartitionFileOverride?>(null) }
    var confirmFlashReason by remember { mutableStateOf<Pair<String, String>?>(null) }

    val safZipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { viewModel.extractAndFlashZip(it) }
    }
    val safFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let { viewModel.loadRomFolder(it) }
    }
    val overridePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) viewModel.addOrReplacePartitionFiles(uris)
    }

    val missingImagesCount = remember(tasks) { tasks.count { it.type == TaskType.FLASH && !it.isFilePresent } }
    val showExecutionPanel = isFlashingActive ||
        flashState == FlashExecutionState.COMPLETED ||
        flashState == FlashExecutionState.FAILED ||
        flashState == FlashExecutionState.CANCELLED

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ROM Source Card
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("ROM Package / Folder", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = if (scriptName.isNullOrBlank())
                                "Choose a Fastboot ROM .zip, .tgz, or unpacked folder"
                            else
                                "$scriptName • $sourceKind",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (scriptName.isNullOrBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MiCyan,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!scriptName.isNullOrBlank() && !isFlashingActive) {
                        IconButton(onClick = viewModel::clearLoadedRom) {
                            Icon(Icons.Rounded.Close, contentDescription = "Unload ROM")
                        }
                    }
                }

                if (isZipExtracting) {
                    LinearProgressIndicator(
                        progress = { (zipProgress.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = MiCyan
                    )
                    Text(
                        text = zipProgress.currentFile.ifBlank { "Inspecting archive..." },
                        style = MaterialTheme.typography.labelSmall,
                        color = MiCyan
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = { showRomPicker = true },
                        enabled = !isFlashingActive && !isZipExtracting,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (scriptName.isNullOrBlank()) "Choose ROM" else "Change ROM")
                    }
                    if (tasks.isNotEmpty() || extractedPartitions.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { showInspectedDialog = true },
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.Checklist, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Inspect (${tasks.size})")
                        }
                    }
                }
            }
        }

        if (tasks.isNotEmpty() && !showExecutionPanel) {
            if (viewModel.isXiaomiTargetConnected()) {
                StatusBanner(
                    message = "Xiaomi target detected — Anti-rollback risk if flashing older firmware. Universal Flasher does not verify Xiaomi ARB index; use Mi Flash for official Xiaomi packages.",
                    isError = true
                )
            }

            val devProduct = deviceInfo?.productName?.trim().orEmpty()
            val packageNameLower = scriptName.lowercase()
            val looksNamedForCodename = devProduct.isNotBlank() &&
                !devProduct.equals("Unknown", ignoreCase = true) &&
                !packageNameLower.contains(devProduct.lowercase()) &&
                (packageNameLower.contains("_images_") || packageNameLower.contains("fastboot"))
            if (looksNamedForCodename) {
                StatusBanner(
                    message = "Product check: connected device reports '$devProduct', which was not matched in '$scriptName'. Verify ROM compatibility before flashing.",
                    isError = true
                )
            }

            if (missingImagesCount > 0) {
                StatusBanner(
                    message = "$missingImagesCount flash command(s) reference missing image files. Inspect order before starting.",
                    isError = true
                )
            }

            // Guided 5-step wizard card
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    val stepIndex = RomWizardStep.entries.indexOf(wizardStep) + 1
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AssistChip(
                            onClick = {},
                            label = { Text("Step $stepIndex of 5") }
                        )
                        Row {
                            if (wizardStep != RomWizardStep.BOOT_SELECTION) {
                                TextButton(onClick = {
                                    val prev = RomWizardStep.entries.getOrNull(stepIndex - 2) ?: RomWizardStep.BOOT_SELECTION
                                    viewModel.setRomWizardStep(prev)
                                }) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Back")
                                }
                            }
                            if (wizardStep != RomWizardStep.SUMMARY) {
                                TextButton(onClick = { viewModel.setRomWizardStep(RomWizardStep.SUMMARY) }) {
                                    Text("Review")
                                }
                            }
                        }
                    }

                    when (wizardStep) {
                        RomWizardStep.BOOT_SELECTION -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Target Slot & Post-Flash Reboot", style = MaterialTheme.typography.titleMedium)
                                FeatureHelpIconButton(UniversalHelpTopic.BOOT_SLOT, onShowHelp)
                            }
                            SlotSegmentedToggle(
                                selectedSlot = selectedSlot,
                                onSlotSelected = viewModel::setSelectedRomSlot
                            )
                            Text("After flashing completes", style = MaterialTheme.typography.labelLarge)
                            val rebootOptions = remember {
                                listOf(
                                    "system" to "Reboot System",
                                    "recovery" to "Recovery",
                                    "bootloader" to "Fastboot",
                                    "none" to "Stay Here"
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rebootOptions.forEach { (optKey, label) ->
                                    val isSelected = (!rebootAfterFlash && optKey == "none") ||
                                        (rebootAfterFlash && rebootTarget == optKey)
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = {
                                            if (optKey == "none") viewModel.setPostFlashRebootOption(false)
                                            else viewModel.setPostFlashRebootOption(true, optKey)
                                        },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            Button(
                                onClick = { viewModel.setRomWizardStep(RomWizardStep.WIPE_DATA) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("Next: Data Wipe Option")
                            }
                        }

                        RomWizardStep.WIPE_DATA -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Keep Data or Clean Flash?", style = MaterialTheme.typography.titleMedium)
                                FeatureHelpIconButton(UniversalHelpTopic.WIPE_DATA, onShowHelp)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                WizardChoiceCard(
                                    title = "Keep Data",
                                    subtitle = "Dirty flash / update",
                                    selected = !wipeDataEnabled,
                                    accent = MiCyan,
                                    onClick = { viewModel.setWipeDataEnabled(false) },
                                    modifier = Modifier.weight(1f)
                                )
                                WizardChoiceCard(
                                    title = "Wipe Data",
                                    subtitle = "Clean flash (erases files)",
                                    selected = wipeDataEnabled,
                                    accent = StatusDanger,
                                    onClick = { viewModel.setWipeDataEnabled(true) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Button(
                                onClick = { viewModel.setRomWizardStep(RomWizardStep.CUSTOM_PARTITIONS) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("Next: Custom Partition Overrides")
                            }
                        }

                        RomWizardStep.CUSTOM_PARTITIONS -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Custom .img Overrides (Optional)", style = MaterialTheme.typography.titleMedium)
                                FeatureHelpIconButton(UniversalHelpTopic.CUSTOM_PARTITIONS, onShowHelp)
                            }
                            Text(
                                text = "Add or replace boot.img, init_boot.img, recovery.img, or vbmeta.img. Tap a chip to change target partition.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { overridePicker.launch(arrayOf("*/*")) },
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.NoteAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Add .img Files")
                                }
                                if (overrides.isNotEmpty()) {
                                    TextButton(onClick = viewModel::clearPartitionOverrides) {
                                        Text("Clear (${overrides.size})")
                                    }
                                }
                            }
                            if (overrides.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    overrides.forEach { item ->
                                        InputChip(
                                            selected = true,
                                            onClick = { editingOverride = item },
                                            label = { Text("${item.targetStem} <- ${item.fileName}") },
                                            trailingIcon = {
                                                Icon(
                                                    Icons.Rounded.Close,
                                                    contentDescription = "Remove",
                                                    modifier = Modifier
                                                        .size(16.dp)
                                                        .clickable { viewModel.removePartitionOverride(item.id) }
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                            Button(
                                onClick = { viewModel.setRomWizardStep(RomWizardStep.VBMETA_VERITY) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("Next: VBMeta Verification")
                            }
                        }

                        RomWizardStep.VBMETA_VERITY -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("VBMeta Verification", style = MaterialTheme.typography.titleMedium)
                                FeatureHelpIconButton(UniversalHelpTopic.VBMETA_VERITY, onShowHelp)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Disable dm-verity & verification", style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        text = if (hasVbmeta) "VBMeta detected in ROM script" else "Recommended only for custom/port ROMs",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = disableVbmetaVerity,
                                    onCheckedChange = viewModel::setDisableVbmetaVerity
                                )
                            }
                            Button(
                                onClick = { viewModel.setRomWizardStep(RomWizardStep.SUMMARY) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("Next: Final Review")
                            }
                        }

                        RomWizardStep.SUMMARY -> {
                            Text("Ready to Flash (${tasks.size} steps)", style = MaterialTheme.typography.titleMedium)
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ReviewRow("Target Slot", selectedSlot.uppercase())
                                    ReviewRow("Data Wipe", if (wipeDataEnabled) "CLEAN FLASH (Erase Data)" else "Keep Userdata")
                                    ReviewRow("Custom Overrides", if (overrides.isEmpty()) "None" else "${overrides.size} file(s)")
                                    ReviewRow("VBMeta Verity", if (disableVbmetaVerity) "Disabled (--disable-verity)" else "Default")
                                    ReviewRow(
                                        "Post-Flash Reboot",
                                        if (!rebootAfterFlash) "Stay Here" else rebootTarget.replaceFirstChar { it.uppercase() }
                                    )
                                }
                            }
                            Button(
                                onClick = {
                                    val criticalParts = setOf("xbl", "xbl_config", "abl", "sbl1", "preloader", "lk", "tz", "rpm", "tee", "hyp", "modem")
                                    val hasWipeOrErase = wipeDataEnabled || tasks.any {
                                        it.type == TaskType.WIPE || (it.type == TaskType.ERASE && it.partition.equals("userdata", true))
                                    }
                                    val hasWipeSuper = tasks.any { FlashScriptParser.isWipeSuperTask(it) }
                                    val matchedCritical = tasks
                                        .filter { it.type == TaskType.FLASH }
                                        .map { FlashScriptParser.normalizePartitionStem(it.partition) }
                                        .filter { it in criticalParts }
                                        .distinct()

                                    if (hasWipeOrErase || hasWipeSuper || matchedCritical.isNotEmpty()) {
                                        val reasons = buildList {
                                            if (hasWipeOrErase) add("formats userdata (erases all photos, apps & files)")
                                            if (hasWipeSuper) add("wipes super dynamic partitions")
                                            if (matchedCritical.isNotEmpty()) add("flashes critical firmware (${matchedCritical.take(5).joinToString(", ")})")
                                        }
                                        val title = if (hasWipeOrErase) "Confirm Wipe & Flash ROM" else "Confirm Critical Firmware Flash"
                                        val msg = "This flash plan ${reasons.joinToString(" and ")}. Only proceed for unlocked bootloaders with verified firmware."
                                        confirmFlashReason = title to msg
                                    } else {
                                        onStartServiceNotice("Flashing ROM (${tasks.size} steps)")
                                        viewModel.startFlashingScript()
                                    }
                                },
                                enabled = fastbootMode.isBootloaderOrFastbootd,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp),
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                            ) {
                                Icon(Icons.Rounded.FlashOn, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = if (fastbootMode.isBootloaderOrFastbootd) "Start ROM Flash" else "Connect Fastboot Device",
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showExecutionPanel) {
            UniversalProgressCard(
                progressFlow = viewModel.executionProgress,
                zipProgressFlow = viewModel.zipProgress,
                onPause = viewModel::pauseExecution,
                onResume = viewModel::resumeExecution,
                onCancel = viewModel::cancelExecution
            )
            OutlinedButton(
                onClick = { showLiveTasksDialog = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.Checklist, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("View Task Progress (${tasks.size})")
            }
            if (!isFlashingActive) {
                OutlinedButton(
                    onClick = viewModel::resetFlashStateToWizard,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Back to ROM Setup")
                }
            }
        }

        UniversalConsoleCard(
            logsFlow = viewModel.logs,
            isExpanded = isLogExpanded,
            onToggleExpanded = viewModel::toggleLogExpanded,
            onClearLogs = viewModel::clearLogs,
            onShareLog = viewModel::shareLogFile,
            onMessage = onMessage
        )
    }

    if (showRomPicker) {
        UniversalFilePickerDialog(
            title = "Select ROM Package or Folder",
            subtitle = "Pick a fastboot .zip / .tgz archive or an unpacked ROM folder",
            filter = UniversalPickerFilter.ROM_OR_FOLDER,
            onDismiss = { showRomPicker = false },
            onFilePicked = { file -> viewModel.loadRomZipFile(file) },
            onFolderPicked = { dir -> viewModel.loadRomFromDirectory(dir) },
            onFallbackSafDocument = { safZipPicker.launch(arrayOf("*/*")) },
            onFallbackSafFolder = { safFolderPicker.launch(null) }
        )
    }

    if (showInspectedDialog) {
        ExtractedPartitionsDialog(
            romTitle = scriptName.ifBlank { "Loaded ROM" },
            extractedPartitions = extractedPartitions,
            plannedTasks = tasks,
            selectedSlotLabel = selectedSlot.uppercase(),
            formatBytes = viewModel::formatBytes,
            onDismiss = { showInspectedDialog = false }
        )
    }

    editingOverride?.let { targetOverride ->
        PartitionTargetPickerDialog(
            currentTarget = targetOverride.targetStem,
            suggestedTargets = viewModel.getSuggestedPartitionTargets(),
            onDismiss = { editingOverride = null },
            onSelectTarget = { newPart ->
                viewModel.remapPartitionOverride(targetOverride.id, newPart)
            }
        )
    }

    if (showLiveTasksDialog) {
        LiveTaskPipelineDialog(
            tasks = tasks,
            onDismiss = { showLiveTasksDialog = false }
        )
    }

    confirmFlashReason?.let { (title, message) ->
        DestructiveConfirmDialog(
            title = title,
            message = message,
            confirmLabel = "Confirm & Flash",
            requireAcknowledgeCheck = true,
            onDismiss = { confirmFlashReason = null },
            onConfirm = {
                onStartServiceNotice("Flashing ROM (${tasks.size} steps)")
                viewModel.startFlashingScript()
            }
        )
    }
}

@Composable
private fun WizardChoiceCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    accent: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (selected) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        border = BorderStroke(1.5.dp, if (selected) accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (selected) accent else MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ReviewRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}
