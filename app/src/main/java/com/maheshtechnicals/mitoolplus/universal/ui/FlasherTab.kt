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
import com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy
import com.maheshtechnicals.mitoolplus.universal.script.FlashExecutor
import com.maheshtechnicals.mitoolplus.universal.script.FlashTask
import com.maheshtechnicals.mitoolplus.universal.script.requiresRomAcknowledgement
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
    val planSummary by viewModel.planSummary.collectAsState()
    val resizeRomImages by viewModel.resizeRomImages.collectAsState()
    val preparingResizePlan by viewModel.preparingResizePlan.collectAsState()
    val resizePlanError by viewModel.resizePlanError.collectAsState()
    val isLoadingRom by viewModel.isLoadingRom.collectAsState()
    val canStartPlan = !preparingResizePlan && resizePlanError == null && !isLoadingRom
    val slotOptions by viewModel.slotOptions.collectAsState()
    val hasProvidedScript by viewModel.hasProvidedScript.collectAsState()
    val planNotes by viewModel.planNotes.collectAsState()
    val scriptCapabilities by viewModel.scriptCapabilities.collectAsState()
    val useProvidedScript by viewModel.useProvidedScript.collectAsState()
    val scriptHandlesWipe = useProvidedScript && scriptCapabilities.hasFormatCommand
    val scriptOwnsPlan = useProvidedScript && scriptCapabilities.hidesFourWayWizard
    val extractedPartitions by viewModel.extractedPartitions.collectAsState()
    val isFlashingActive by viewModel.isFlashingActive.collectAsState()
    val flashState by viewModel.flashExecutionState.collectAsState()
    val failureDiagnostic by viewModel.failureDiagnostic.collectAsState()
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
    val unknownOverride by viewModel.pendingUnknownOverride.collectAsState()
    val overrides by viewModel.partitionOverrides.collectAsState()
    val extractedBytes by viewModel.extractedStorageBytes.collectAsState()
    var showRemoveRom by remember { mutableStateOf(false) }
    var showCleanup by remember { mutableStateOf(false) }
    var showCancelFlash by remember { mutableStateOf(false) }
    var removeOverrideId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(scriptName, isZipExtracting, isFlashingActive) { viewModel.refreshExtractedStorage() }

    var showRomPicker by remember { mutableStateOf(false) }
    var showInspectedDialog by remember { mutableStateOf(false) }
    var showLiveTasksDialog by remember { mutableStateOf(false) }
    var editingOverride by remember { mutableStateOf<PartitionFileOverride?>(null) }
    var pendingFlashPlan by remember { mutableStateOf<List<FlashTask>?>(null) }
    var skipWarningStem by remember { mutableStateOf<String?>(null) }
    var showPlanSteps by remember { mutableStateOf(false) }

    fun startPlan() {
        if (!canStartPlan) return
        if (planSummary.destructive > 0 || viewModel.slotSwitchTarget(tasks) != null) pendingFlashPlan = tasks
        else {
            onStartServiceNotice("Flashing ROM (${tasks.size} steps)")
            viewModel.startFlashingScript()
        }
    }

    // One ROM archive, or several loose images and scripts (G-30).
    val safRomPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.openRomDocuments(uris)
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
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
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
                                "Choose a ROM archive (.zip, .7z, .tar, .tgz), payload.bin, .img files or a folder"
                            else
                                "$scriptName • $sourceKind",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (scriptName.isNullOrBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MiCyan,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!scriptName.isNullOrBlank() && !isFlashingActive) {
                        IconButton(onClick = { showRemoveRom = true }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Unload ROM")
                        }
                    }
                }

                if (isLoadingRom) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = MiOrange)
                    Text("Reading the ROM files…", style = MaterialTheme.typography.bodySmall)
                }
                if (isZipExtracting) {
                    UnpackProgressPanel(
                        progress = zipProgress,
                        formatBytes = viewModel::formatBytes,
                        onCancel = viewModel::cancelRomExtraction
                    )
                } else if (extractedBytes > 0L && !isFlashingActive) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Extracted files: ${viewModel.formatBytes(extractedBytes)}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "Stored in app storage (Android/data). Cleaned automatically after a successful flash.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { showCleanup = true }) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Clean up")
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = { showRomPicker = true },
                        enabled = !isFlashingActive && !isZipExtracting,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (scriptName.isNullOrBlank()) "Choose ROM" else "Change ROM")
                    }
                    if (tasks.isNotEmpty() || extractedPartitions.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { showInspectedDialog = true },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Checklist, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Inspect (${tasks.size})")
                        }
                    }
                }
            }
        }

        if (preparingResizePlan) Text("Checking logical partition image sizes…")
        resizePlanError?.let { StatusBanner(message = it, isError = true) }
        // A blocked plan is empty, but the user must still be able to change the method, slot or files (G-19).
        if ((tasks.isNotEmpty() || (resizePlanError != null && scriptName.isNotBlank())) && !showExecutionPanel) {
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
                // Whole words only: product "ice" must not match "device" in a package name (audit E5).
                devProduct.lowercase() !in packageNameLower.split(Regex("[^a-z0-9]+")) &&
                (packageNameLower.contains("_images_") || packageNameLower.contains("fastboot"))
            if (looksNamedForCodename) {
                StatusBanner(
                    message = "Product check: connected device reports '$devProduct', which was not matched in '$scriptName'. Verify ROM compatibility before flashing.",
                    isError = true
                )
            }

            planNotes.forEach { note -> StatusBanner(message = note) }

            if (missingImagesCount > 0) {
                StatusBanner(
                    message = "$missingImagesCount flash command(s) reference missing image files. Inspect order before starting.",
                    isError = true
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${planSummary.steps} steps • ${planSummary.destructive} destructive", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { showPlanSteps = true }, enabled = !preparingResizePlan) { Text("View Steps") }
            }
            if (tasks.any { it.type == TaskType.FLASH &&
                    FlashExecutor.isLogicalPartitionTarget(it.partition) &&
                    CommandPolicy.stripSlot(it.partition.lowercase()) != "super"
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Resize logical partitions to image size")
                        Text("Review exact destinations and byte counts in View Steps.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = resizeRomImages, onCheckedChange = viewModel::setResizeRomImages)
                }
                if (resizeRomImages && canStartPlan && tasks.none { it.resizeForNextImage }) {
                    Text("No resize step was added. Check the image size, destination slot, and existing script steps.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            if (hasProvidedScript && (scriptCapabilities.hidesFourWayWizard || resizePlanError != null || !useProvidedScript)) {
                Card {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Flashing Script Detected", style = MaterialTheme.typography.titleMedium)
                        if (scriptOwnsPlan) Text("Slot switching and data wipe are handled by the script.")
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = useProvidedScript, onClick = { viewModel.chooseFlashMethod(true) },
                                label = { Text("Use Provided Script") })
                            FilterChip(selected = !useProvidedScript, onClick = { viewModel.chooseFlashMethod(false) },
                                label = { Text("Built-in 4-Way") })
                        }
                        // The wizard that lists replacement files is hidden here, so they are shown (and removable) too (G-01).
                        if (scriptOwnsPlan && overrides.isNotEmpty()) {
                            Text("Replacement files in use", style = MaterialTheme.typography.labelLarge)
                            OverrideChips(overrides, onEdit = { editingOverride = it }, onRemove = { removeOverrideId = it.id })
                            TextButton(onClick = viewModel::clearPartitionOverrides) { Text("Clear (${overrides.size})") }
                        }
                    }
                }
            }
            if (scriptOwnsPlan) {
                Button(onClick = ::startPlan, enabled = canStartPlan && fastbootMode.isBootloaderOrFastbootd) {
                    Text("Start Flashing")
                }
            }

            // Guided 5-step wizard card
            if (!scriptOwnsPlan) Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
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
                            if (slotOptions.isEmpty()) {
                                Text(
                                    "The flash script sets the slot.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else SlotSegmentedToggle(
                                selectedSlot = selectedSlot,
                                onSlotSelected = viewModel::setSelectedRomSlot,
                                options = slotOptions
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
                                shape = RoundedCornerShape(12.dp)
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
                                shape = RoundedCornerShape(12.dp)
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
                                OverrideChips(overrides, onEdit = { editingOverride = it }, onRemove = { removeOverrideId = it.id })
                            }
                            Button(
                                onClick = { viewModel.setRomWizardStep(RomWizardStep.VBMETA_VERITY) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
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
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("Next: Final Review")
                            }
                        }

                        RomWizardStep.SUMMARY -> {
                            Text(
                                if (resizePlanError != null) "Plan blocked - see the message above" else "Ready to Flash (${tasks.size} steps)",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ReviewRow("Target Slot", if (slotOptions.isEmpty()) "Set by script" else selectedSlot.uppercase())
                                    // A script may write userdata on its own: never call that "Keep Userdata" (G-06).
                                    val writesData = tasks.any { CommandPolicy.touchesUserData(it.rawCommandLine) }
                                    ReviewRow("Data Wipe", when {
                                        scriptHandlesWipe -> "Handled by provided script"
                                        wipeDataEnabled -> "CLEAN FLASH (Erase Data)"
                                        writesData -> "ERASES DATA (script)"
                                        else -> "Keep Userdata"
                                    })
                                    ReviewRow("Custom Overrides", if (overrides.isEmpty()) "None" else "${overrides.size} file(s)")
                                    ReviewRow("VBMeta Verity", if (disableVbmetaVerity) "Disabled (--disable-verity)" else "Default")
                                    ReviewRow(
                                        "Post-Flash Reboot",
                                        if (!rebootAfterFlash) "Stay Here" else rebootTarget.replaceFirstChar { it.uppercase() }
                                    )
                                }
                            }
                            Button(
                                onClick = ::startPlan,
                                enabled = canStartPlan && fastbootMode.isBootloaderOrFastbootd,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 44.dp),
                                shape = RoundedCornerShape(12.dp),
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

        if (flashState == FlashExecutionState.FAILED) {
            failureDiagnostic?.let { diagnostic ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(diagnostic.title, style = MaterialTheme.typography.titleMedium)
                        Text(diagnostic.explanation, style = MaterialTheme.typography.bodyMedium)
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            if (diagnostic.canSwitchFastbootd) {
                                TextButton(onClick = viewModel::switchToFastbootdAfterFailure,
                                    enabled = fastbootMode == com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode.BOOTLOADER
                                ) { Text("Switch to FastbootD") }
                            }
                            TextButton(onClick = viewModel::expandFlashLog) { Text("View log") }
                            TextButton(onClick = viewModel::shareLogFile) { Text("Share log") }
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
                onCancel = { showCancelFlash = true }
            )
            OutlinedButton(
                onClick = { showLiveTasksDialog = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.Checklist, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("View Task Progress (${tasks.size})")
            }
            if (!isFlashingActive) {
                OutlinedButton(
                    onClick = viewModel::resetFlashStateToWizard,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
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

    if (showCancelFlash) {
        ConfirmRemoveDialog(
            title = "Stop flashing?",
            message = "The image being written right now stays partly written. The phone may not boot until the ROM is flashed again.",
            confirmLabel = "Stop flashing",
            dismissLabel = "Keep flashing",
            onConfirm = {
                showCancelFlash = false
                viewModel.cancelExecution()
            },
            onDismiss = { showCancelFlash = false }
        )
    }
    if (showRemoveRom) {
        val romIsExtracted = sourceKind == "archive"
        ConfirmRemoveDialog(
            title = "Remove this ROM?",
            message = "\"${scriptName}\" will be unloaded from the flasher. The original file is not touched.",
            confirmLabel = "Remove",
            checkboxLabel = if (romIsExtracted && extractedBytes > 0L)
                "Also delete extracted files (${viewModel.formatBytes(extractedBytes)})" else null,
            onConfirm = { alsoDelete ->
                showRemoveRom = false
                viewModel.clearLoadedRom(deleteExtractedFiles = alsoDelete)
            },
            onDismiss = { showRemoveRom = false }
        )
    }
    if (showCleanup) {
        ConfirmRemoveDialog(
            title = "Clean up extracted files?",
            message = "Deletes ${viewModel.formatBytes(extractedBytes)} of unpacked ROM images from app storage." +
                if (sourceKind == "archive" && scriptName.isNotBlank()) " The loaded ROM will be unloaded; pick it again to re-extract." else "",
            confirmLabel = "Delete",
            onConfirm = {
                showCleanup = false
                viewModel.cleanExtractedFiles()
            },
            onDismiss = { showCleanup = false }
        )
    }
    removeOverrideId?.let { id ->
        val name = overrides.firstOrNull { it.id == id }?.fileName.orEmpty()
        ConfirmRemoveDialog(
            title = "Remove replacement file?",
            message = "Stop using \"$name\" in place of the ROM's own image?",
            onConfirm = {
                removeOverrideId = null
                viewModel.removePartitionOverride(id)
            },
            onDismiss = { removeOverrideId = null }
        )
    }

    if (showRomPicker) {
        UniversalFilePickerDialog(
            title = "Select ROM Package or Folder",
            subtitle = "Pick a ROM archive or unpacked ROM folder",
            filter = UniversalPickerFilter.ROM_OR_FOLDER,
            onDismiss = { showRomPicker = false },
            onFilePicked = { file -> viewModel.openRomFile(file) },
            onFolderPicked = { dir -> viewModel.loadRomFromDirectory(dir) },
            onFallbackSafDocument = { safRomPicker.launch(arrayOf("*/*")) },
            onFallbackSafFolder = { safFolderPicker.launch(null) }
        )
    }

    if (showInspectedDialog) {
        ExtractedPartitionsDialog(
            romTitle = scriptName.ifBlank { "Loaded ROM" },
            extractedPartitions = extractedPartitions,
            plannedTasks = tasks,
            selectedSlotLabel = viewModel.planSlotLabel(),
            formatBytes = viewModel::formatBytes,
            onSkipChanged = { item ->
                if (!item.isExcluded && viewModel.needsPartitionSkipWarning(item.stem)) skipWarningStem = item.stem
                else viewModel.togglePartitionExclusion(item.stem)
            },
            onDismiss = { showInspectedDialog = false }
        )
    }

    unknownOverride?.let { candidate ->
        PartitionTargetPickerDialog(
            currentTarget = candidate.suggestedStem,
            suggestedTargets = viewModel.getSuggestedPartitionTargets(),
            title = "Choose partition for ${candidate.fileName}",
            dismissOnSelect = false,
            onDismiss = { viewModel.finishUnknownPartitionOverride(candidate, null) },
            onSelectTarget = { viewModel.finishUnknownPartitionOverride(candidate, it) }
        )
    }

    skipWarningStem?.let { stem ->
        DestructiveConfirmDialog(
            title = "Skip $stem?",
            message = "Skipping this can leave the phone unbootable.",
            confirmLabel = "Skip Image",
            onDismiss = { skipWarningStem = null },
            onConfirm = { viewModel.togglePartitionExclusion(stem, warningAccepted = true) }
        )
    }

    editingOverride?.let { targetOverride ->
        PartitionTargetPickerDialog(
            currentTarget = targetOverride.targetLabel,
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
            progressFlow = viewModel.executionProgress,
            onDismiss = { showLiveTasksDialog = false }
        )
    }

    if (showPlanSteps) {
        PlanStepsDialog(tasks, planSummary, onDismiss = { showPlanSteps = false })
    }

    pendingFlashPlan?.let { reviewed ->
        val switchTo = viewModel.slotSwitchTarget(reviewed)
        DestructiveConfirmDialog(
            title = if (reviewed.any { it.isDestructive }) "Review Destructive Steps" else "Confirm Slot Switch",
            message = buildString {
                append("Device: ").append(deviceInfo?.productName?.takeIf { it.isNotBlank() } ?: "unknown")
                append(" • ").append(viewModel.planSlotLabel()).append("\n")
                append(reviewed.size).append(" steps, ").append(reviewed.count { it.isDestructive }).append(" destructive\n")
                if (switchTo != null) {
                    append("\nThe phone will be switched to slot ").append(switchTo.uppercase())
                        .append(", which is not the slot it runs from now.\n")
                }
                if (reviewed.any { CommandPolicy.touchesUserData(it.rawCommandLine) }) {
                    append("\nALL USER DATA ON THE PHONE WILL BE ERASED.\n")
                }
                append("\n")
                append(reviewed.filter { it.isDestructive }.joinToString("\n") { "${it.id}. ${it.rawCommandLine}" })
            },
            confirmLabel = "Confirm & Flash",
            requireAcknowledgeCheck = reviewed.requiresRomAcknowledgement() || switchTo != null ||
                reviewed.any { CommandPolicy.touchesUserData(it.rawCommandLine) },
            acknowledgeLabel = "I checked the device and these steps",
            onDismiss = { pendingFlashPlan = null },
            onConfirm = {
                onStartServiceNotice("Flashing ROM (${reviewed.size} steps)")
                viewModel.startFlashingScript(reviewed)
            }
        )
    }
}

@Composable
private fun OverrideChips(
    overrides: List<PartitionFileOverride>,
    onEdit: (PartitionFileOverride) -> Unit,
    onRemove: (PartitionFileOverride) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        overrides.forEach { item ->
            InputChip(
                selected = true,
                onClick = { onEdit(item) },
                label = { Text("${item.targetLabel} <- ${item.fileName}") },
                trailingIcon = {
                    IconButton(onClick = { onRemove(item) }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = "Remove ${item.fileName}", modifier = Modifier.size(16.dp))
                    }
                }
            )
        }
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
