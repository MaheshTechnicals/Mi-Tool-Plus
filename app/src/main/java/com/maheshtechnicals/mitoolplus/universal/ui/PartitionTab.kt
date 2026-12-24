package com.maheshtechnicals.mitoolplus.universal.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy
import com.maheshtechnicals.mitoolplus.universal.script.FlashScriptParser
import com.maheshtechnicals.mitoolplus.universal.vm.UniversalViewModel
import java.util.Locale

private val criticalPartitions: Set<String> = com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy.CRITICAL_PARTITIONS

@Composable
fun PartitionTab(
    viewModel: UniversalViewModel,
    onShowHelp: (UniversalHelpTopic) -> Unit,
    onMessage: (String) -> Unit,
    onStartServiceNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val partitionName by viewModel.singlePartitionName.collectAsState()
    val selectedUri by viewModel.singleSelectedFileUri.collectAsState()
    val resizeReview by viewModel.singleImageResizeReview.collectAsState()
    var confirmImageResize by remember(resizeReview) { mutableStateOf(false) }
    val selectedFileName by viewModel.singleSelectedFileName.collectAsState()
    val selectedFileSize by viewModel.singleSelectedFileSize.collectAsState()
    val disableVerity by viewModel.singleDisableVerity.collectAsState()
    val fastbootMode by viewModel.fastbootMode.collectAsState()
    val isGlobalBusy by viewModel.isGlobalBusy.collectAsState()
    val isFlashing by viewModel.isSinglePartitionFlashing.collectAsState()
    val flashPercent by viewModel.singlePartitionProgressPercent.collectAsState()
    val flashStatus by viewModel.singlePartitionStatusText.collectAsState()
    val flashSpeed by viewModel.singlePartitionSpeedMb.collectAsState()

    val showZipExtractDialog by viewModel.showZipPartitionExtractDialog.collectAsState()
    val isInspectingZip by viewModel.isInspectingZipPartitions.collectAsState()
    val inspectedZipName by viewModel.inspectedZipName.collectAsState()
    val inspectedPartitions by viewModel.inspectedZipPartitions.collectAsState()
    val zipError by viewModel.zipInspectionError.collectAsState()
    val selectiveFolderLabel by viewModel.selectiveOutputFolderLabel.collectAsState()
    val selectiveTreeUri by viewModel.selectiveOutputTreeUri.collectAsState()
    val saveToStorage by viewModel.selectiveSaveToStorage.collectAsState()
    val selectiveProgress by viewModel.selectiveExtractProgress.collectAsState()
    val isSelectiveExtracting by viewModel.isSelectiveExtracting.collectAsState()
    val lastSelectiveResult by viewModel.lastSelectiveExtractResult.collectAsState()
    val isLogExpanded by viewModel.isLogExpanded.collectAsState()

    var showTargetPicker by remember { mutableStateOf(false) }
    var showCancelSingle by remember { mutableStateOf(false) }
    var showImageFilePicker by remember { mutableStateOf(false) }
    var showZipFilePicker by remember { mutableStateOf(false) }
    var showCriticalConfirm by remember { mutableStateOf(false) }

    val safImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { viewModel.setSingleSelectedFile(it) }
    }
    val safZipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { viewModel.inspectZipForSingleExtract(it) }
    }
    val safOutputTreePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        // Backing out of the picker returns null and keeps the folder chosen before (G-29).
        uri?.let { viewModel.setSelectiveOutputTreeUri(it) }
    }

    val needsCriticalConfirm = remember(partitionName) {
        val base = partitionName.lowercase(Locale.US).removeSuffix("_a").removeSuffix("_b")
        base in criticalPartitions || CommandPolicy.isDestructive("flash $base")
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        StatusBanner(
            message = "Logical partitions (system, vendor, product, odm) require FastbootD mode. Bootloader handles boot, init_boot, recovery, dtbo, and vbmeta."
        )

        // Target Partition Card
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
                    Text("Target Partition", style = MaterialTheme.typography.titleMedium)
                    FeatureHelpIconButton(UniversalHelpTopic.SINGLE_PARTITION, onShowHelp)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = partitionName.ifBlank { "Not chosen" },
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.headlineSmall,
                            color = MiCyan
                        )
                        Text(
                            text = "Tap Change to pick another target or custom partition",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalButton(
                        onClick = { showTargetPicker = true },
                        enabled = !isFlashing,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Change")
                    }
                }
            }
        }

        // Selective Partition Extractor Card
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
                    Text("Extract .img from ROM ZIP / payload.bin", style = MaterialTheme.typography.titleMedium)
                    FeatureHelpIconButton(UniversalHelpTopic.ZIP_EXTRACT, onShowHelp)
                }
                Text(
                    text = "Inspect any local ROM .zip or OTA package and extract only boot, init_boot, vbmeta, or other images on-device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (isSelectiveExtracting) {
                    UnpackProgressPanel(
                        progress = selectiveProgress,
                        formatBytes = viewModel::formatBytes,
                        onCancel = viewModel::cancelSelectiveZipExtraction,
                        title = "Extracting images"
                    )
                } else {
                    Button(
                        onClick = { showZipFilePicker = true },
                        enabled = !isFlashing,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Unarchive, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Browse ZIP / payload.bin")
                    }
                }

                lastSelectiveResult?.let { summary ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = StatusSuccess.copy(alpha = 0.12f)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val isTemporaryResult = summary.destinationDisplayPath == com.maheshtechnicals.mitoolplus.universal.script.RomZipExtractor.TEMPORARY_DESTINATION_LABEL
                            Text(
                                text = if (isTemporaryResult) "Extracted ${summary.savedFiles.size} image(s) for flashing - not saved to Downloads"
                                else "Extracted ${summary.savedFiles.size} image(s) to ${summary.destinationDisplayPath}",
                                style = MaterialTheme.typography.bodySmall,
                                color = StatusSuccess,
                                fontWeight = FontWeight.SemiBold
                            )
                            summary.savedFiles.take(8).forEach { image ->
                                TextButton(onClick = { viewModel.loadExtractedImageForSingleFlash(image) }) {
                                    Text("Load ${image.fileName} to Flasher")
                                }
                            }
                            if (isTemporaryResult) {
                                TextButton(onClick = viewModel::deleteTemporaryImages) { Text("Delete temporary images") }
                            } else {
                                TextButton(onClick = viewModel::clearLastSelectiveExtractResult) { Text("Dismiss") }
                            }
                        }
                    }
                }
            }
        }

        // Image File & Flash Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Image File to Flash", style = MaterialTheme.typography.titleMedium)
                    FeatureHelpIconButton(UniversalHelpTopic.SINGLE_PARTITION, onShowHelp)
                }

                OutlinedButton(
                    onClick = { showImageFilePicker = true },
                    enabled = !isFlashing,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.SdStorage, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (selectedFileName.isNullOrBlank()) "Pick .img / .bin File"
                        else "${selectedFileName} (${viewModel.formatBytes(selectedFileSize)})",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Disable AVB / Verity", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "Appends --disable-verity --disable-verification for vbmeta flashes",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = disableVerity, onCheckedChange = viewModel::setSingleDisableVerity)
                }

                // A target the user chose is kept when a file is picked, so say when the two names disagree (G-38).
                val fileStem = FlashScriptParser.normalizePartitionStem(selectedFileName)
                if (selectedFileName.isNotBlank() && partitionName.isNotBlank() &&
                    fileStem != FlashScriptParser.normalizePartitionStem(partitionName) &&
                    fileStem in viewModel.getSuggestedPartitionTargets()
                ) {
                    Text(
                        "$selectedFileName looks like a $fileStem image, but the target is $partitionName.",
                        style = MaterialTheme.typography.bodySmall,
                        color = StatusWarning
                    )
                }

                if (isFlashing) {
                    LinearProgressIndicator(
                        progress = { (flashPercent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = MiOrange
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(flashStatus, style = MaterialTheme.typography.bodySmall, color = MiCyan)
                        if (flashSpeed > 0.0) {
                            Text(
                                text = String.format(Locale.US, "%.1f MB/s", flashSpeed),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelMedium,
                                color = StatusSuccess
                            )
                        }
                    }
                }

                if (com.maheshtechnicals.mitoolplus.universal.script.FlashExecutor.isLogicalPartitionTarget(partitionName) &&
                    CommandPolicy.stripSlot(partitionName.lowercase()) != "super"
                ) {
                    OutlinedButton(
                        onClick = viewModel::prepareSingleImageResize,
                        enabled = selectedUri != null && fastbootMode.isBootloaderOrFastbootd && !isFlashing && !isGlobalBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("View Steps for Resize & Flash") }
                }

                if (isFlashing) {
                    OutlinedButton(
                        onClick = { showCancelSingle = true },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDanger),
                        border = BorderStroke(1.dp, StatusDanger.copy(alpha = 0.6f))
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Cancel flash")
                    }
                }
                Button(
                    onClick = {
                        if (needsCriticalConfirm) showCriticalConfirm = true
                        else viewModel.flashSinglePartition()
                    },
                    enabled = selectedUri != null && partitionName.isNotBlank() &&
                        fastbootMode.isBootloaderOrFastbootd && !isFlashing && !isGlobalBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                ) {
                    Icon(Icons.Rounded.FlashOn, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = when {
                            !fastbootMode.isBootloaderOrFastbootd -> "Connect Fastboot / FastbootD Device"
                            partitionName.isBlank() -> "Choose a target partition"
                            else -> "Flash $partitionName"
                        },
                        fontWeight = FontWeight.Bold
                    )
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

    if (showCancelSingle) {
        ConfirmRemoveDialog(
            title = "Stop this flash?",
            message = "The partition is only partly written. Flash it again before rebooting, or the phone may not boot.",
            confirmLabel = "Stop flashing",
            dismissLabel = "Keep flashing",
            onConfirm = {
                showCancelSingle = false
                viewModel.cancelSingleFlash()
            },
            onDismiss = { showCancelSingle = false }
        )
    }

    if (showTargetPicker) {
        PartitionTargetPickerDialog(
            currentTarget = partitionName,
            suggestedTargets = viewModel.getSuggestedPartitionTargets(),
            onDismiss = { showTargetPicker = false },
            onSelectTarget = viewModel::setSinglePartitionTarget
        )
    }

    if (showImageFilePicker) {
        UniversalFilePickerDialog(
            title = "Select Partition Image",
            subtitle = "Pick boot.img, init_boot.img, recovery.img, vbmeta.img, or super.img",
            filter = UniversalPickerFilter.IMAGE_OR_FILE,
            onDismiss = { showImageFilePicker = false },
            onFilePicked = { file -> viewModel.setSingleSelectedFile(Uri.fromFile(file)) },
            onFallbackSafDocument = { safImagePicker.launch(arrayOf("*/*")) }
        )
    }

    if (showZipFilePicker) {
        UniversalFilePickerDialog(
            title = "Select ROM ZIP to Inspect",
            subtitle = "Choose a ROM archive containing payload.bin or fastboot .img files",
            filter = UniversalPickerFilter.ZIP_OR_PAYLOAD,
            onDismiss = { showZipFilePicker = false },
            onFilePicked = { file -> viewModel.inspectZipFileForSingleExtract(file) },
            onFallbackSafDocument = { safZipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
        )
    }

    if (showZipExtractDialog) {
        ZipPartitionExtractorDialog(
            archiveName = inspectedZipName,
            isInspecting = isInspectingZip,
            partitions = inspectedPartitions,
            errorMessage = zipError,
            outputFolderLabel = selectiveFolderLabel,
            isCustomOutputFolder = selectiveTreeUri != null,
            saveToStorage = saveToStorage,
            onSaveToStorageChange = viewModel::setSelectiveSaveToStorage,
            formatBytes = viewModel::formatBytes,
            onDismiss = viewModel::dismissZipPartitionExtractDialog,
            onChooseOutputFolder = { safOutputTreePicker.launch(null) },
            onResetOutputFolder = { viewModel.setSelectiveOutputTreeUri(null) },
            onExtractSelected = viewModel::startSelectiveZipExtraction
        )
    }

    resizeReview?.let { review ->
        if (!confirmImageResize) {
            PlanStepsDialog(
                tasks = review.tasks,
                summary = com.maheshtechnicals.mitoolplus.universal.vm.FlashPlanSummary(
                    review.tasks.size, review.tasks.count { it.isDestructive }, true
                ),
                onDismiss = viewModel::dismissSingleImageResize,
                onReview = { confirmImageResize = true }
            )
        } else {
            DestructiveConfirmDialog(
                title = "Review Destructive Steps",
                message = review.tasks.filter { it.isDestructive }.joinToString("\n") { it.rawCommandLine },
                confirmLabel = "Confirm & Flash",
                requireAcknowledgeCheck = true,
                acknowledgeLabel = "I reviewed these steps",
                onDismiss = { confirmImageResize = false },
                onConfirm = {
                    viewModel.startSingleImageResize(review)
                }
            )
        }
    }

    if (showCriticalConfirm) {
        DestructiveConfirmDialog(
            title = "Critical Partition Warning ($partitionName)",
            message = if (partitionName.equals("super_empty", true))
                "Review both commands: snapshot-update cancel, then update-super:super:wipe."
            else "Flashing a wrong or mismatched image to '$partitionName' can prevent your device from booting to Fastboot.",
            confirmLabel = "Confirm Flash $partitionName",
            requireAcknowledgeCheck = true,
            onDismiss = { showCriticalConfirm = false },
            onConfirm = { viewModel.flashSinglePartition(selectedUri, FlashScriptParser.normalizePartitionStem(partitionName)) }
        )
    }
}
