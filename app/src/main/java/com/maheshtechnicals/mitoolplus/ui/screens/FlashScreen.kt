package com.maheshtechnicals.mitoolplus.ui.screens

import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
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
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.core.FlashPreflight
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.displayLabel
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.FlashTaskState
import com.maheshtechnicals.mitoolplus.data.model.RomPackageType
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning

@Composable
fun FlashScreen(
    device: ConnectedDevice,
    state: FlashTaskState,
    onRomSelected: (Uri, String, Boolean) -> Unit,
    onModeChanged: (FlashMode) -> Unit,
    onAutoRebootChanged: (Boolean) -> Unit,
    onSinglePartitionChanged: (String) -> Unit,
    onOpenAssistantForRecoveryRom: () -> Unit,
    onOpenUniversalFlasher: () -> Unit = {},
    onOpenRomDownload: () -> Unit = {},
    onStartFlash: () -> Unit,
    onPauseFlash: () -> Unit = {},
    onResumeFlash: () -> Unit = {},
    onCancelFlash: () -> Unit
) {
    val context = LocalContext.current
    var showActivityDetails by remember { mutableStateOf(false) }
    var showActionPreview by remember { mutableStateOf(false) }
    var showDestructiveConfirm by remember { mutableStateOf(false) }
    var showAllSteps by remember { mutableStateOf(false) }
    var showFullLog by remember { mutableStateOf(false) }
    var cancelPressed by remember(state.isRunning) { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val name = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
            } ?: uri.lastPathSegment ?: "fastboot_rom.tgz"
            onRomSelected(uri, name, false)
        }
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            val folderName = treeId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Fastboot ROM Folder" }
            onRomSelected(treeUri, folderName, true)
        }
    }

    val isFullRomPackage = state.romType in setOf(
        RomPackageType.TGZ_FASTBOOT,
        RomPackageType.ZIP_FASTBOOT,
        RomPackageType.FOLDER_FASTBOOT
    )
    val hasLockInPlan = state.plannedActions.any {
        it is FastbootAction.OemCommand &&
            it.command.contains("lock", ignoreCase = true) &&
            !it.command.contains("unlock", ignoreCase = true)
    }
    val hasEraseOrWipeInPlan = state.plannedActions.any {
        (it is FastbootAction.Erase && it.partition.equals("userdata", ignoreCase = true)) ||
            it is FastbootAction.WipeSuper
    }

    val codenameMismatch = state.targetProductCodename.isNotBlank() &&
        device.mode == ConnectionMode.FASTBOOT &&
        device.codename.isNotBlank() &&
        device.codename != "—" &&
        !FlashPreflight.codenameMatches(state.targetProductCodename, device.codename)
    val warnings = state.plannedActions.filterIsInstance<FastbootAction.SkippedNotice>().map { it.reason }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        SectionHeader(
            title = "Mi Flash",
            subtitle = "Zero-OOM USB OTG flasher supporting TGZ, TAR, ZIP, Extracted Folders & Single IMG"
        )

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onOpenUniversalFlasher),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Need FastbootD A/B wizard, payload.bin extractor, or ADB sideload?",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "Universal ->",
                    style = MaterialTheme.typography.labelMedium,
                    color = MiCyan,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        StatusBanner(
            message = state.errorMessage ?: state.statusMessage,
            isError = state.errorMessage != null,
            isSuccess = state.isComplete
        )

        // ROM Source Picker Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MiCyan.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (state.isInspecting) {
                        CircularProgressIndicator(modifier = Modifier.size(30.dp), strokeWidth = 3.dp, color = MiCyan)
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.FolderZip,
                            contentDescription = null,
                            tint = MiCyan,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.selectedFileName.ifBlank { "Select Xiaomi / HyperOS ROM" },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = when {
                                state.isInspecting -> "Scanning ROM structure & scripts..."
                                state.romValid -> "${state.romType.label} • ${state.plannedActions.size} steps"
                                else -> "Supports .tgz, .tar.gz, .tar, Fastboot .zip, extracted folders & .img"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                val pickEnabled = !state.isRunning && !state.isInspecting
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    // Narrow cards: icon above label so three buttons never wrap or clip.
                    val compact = maxWidth < 380.dp
                    val shape = RoundedCornerShape(12.dp)
                    @Composable
                    fun Label(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
                        if (compact) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                                Text(text, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                            }
                        } else {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(text, maxLines = 1)
                        }
                    }
                    val pad = if (compact) PaddingValues(horizontal = 4.dp, vertical = 8.dp) else ButtonDefaults.ContentPadding
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                            enabled = pickEnabled, modifier = Modifier.weight(1f), shape = shape, contentPadding = pad
                        ) { Label(Icons.AutoMirrored.Rounded.InsertDriveFile, "Pick File") }
                        OutlinedButton(
                            onClick = { folderPicker.launch(null) },
                            enabled = pickEnabled, modifier = Modifier.weight(1f), shape = shape, contentPadding = pad
                        ) { Label(Icons.Rounded.FolderOpen, "Pick Folder") }
                        Button(
                            onClick = onOpenRomDownload,
                            enabled = pickEnabled, modifier = Modifier.weight(1f), shape = shape, contentPadding = pad
                        ) { Label(Icons.Rounded.Download, "Download") }
                    }
                }

                if (state.romValid) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetaBadge(
                            label = when (state.romType) {
                                RomPackageType.TGZ_FASTBOOT -> "TGZ/TAR"
                                RomPackageType.ZIP_FASTBOOT -> "Fastboot ZIP"
                                RomPackageType.FOLDER_FASTBOOT -> "Folder"
                                RomPackageType.SINGLE_IMAGE -> "Single IMG"
                                else -> state.romType.name
                            },
                            color = MiCyan
                        )
                        if (state.targetProductCodename.isNotBlank()) {
                            MetaBadge(
                                label = "Target: ${state.targetProductCodename}",
                                color = if (codenameMismatch) StatusDanger else StatusSuccess
                            )
                        }
                        if (state.antiRollbackRequired.isNotBlank()) {
                            MetaBadge(label = "ARB v${state.antiRollbackRequired}", color = MiOrange)
                        }
                        if (state.totalRomBytes > 0L) {
                            MetaBadge(label = FormatUtils.formatBytes(state.totalRomBytes), color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }

        if (state.isRecoveryOtaWarning) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = StatusWarning.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Recovery / OTA Package Detected",
                        style = MaterialTheme.typography.titleSmall,
                        color = StatusWarning
                    )
                    Text(
                        text = state.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // Only a real OTA zip can be sideloaded, not a bare payload.bin.
                    if (state.romType == RomPackageType.RECOVERY_OTA_ZIP ||
                        (state.romType == RomPackageType.PAYLOAD_OTA && !state.selectedFileName.endsWith(".bin", ignoreCase = true))
                    ) {
                        Button(
                            onClick = onOpenAssistantForRecoveryRom,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                        ) {
                            Icon(Icons.Rounded.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Open in Mi Assistant (Sideload)")
                        }
                    }
                }
            }
        }

        if (codenameMismatch) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = StatusDanger.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, StatusDanger.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger)
                    Text(
                        text = "Codename mismatch: Connected phone is '${device.codename}', but ROM targets '${state.targetProductCodename}'.",
                        style = MaterialTheme.typography.bodySmall,
                        color = StatusDanger
                    )
                }
            }
        }

        // Single Partition Image Target Selector (also while the name is empty or invalid, so it can be corrected)
        if (state.romType == RomPackageType.SINGLE_IMAGE && !state.isInspecting) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Target Fastboot Partition", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = state.singlePartitionName,
                        onValueChange = onSinglePartitionChanged,
                        label = { Text("Partition Name (e.g. boot, init_boot, vbmeta)") },
                        singleLine = true,
                        enabled = !state.isRunning,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("boot", "init_boot", "recovery", "vendor_boot", "vbmeta", "dtbo", "super").forEach { part ->
                            FilterChip(
                                selected = state.singlePartitionName.equals(part, ignoreCase = true),
                                onClick = { if (!state.isRunning) onSinglePartitionChanged(part) },
                                label = { Text(part) }
                            )
                        }
                    }
                }
            }
        }

        // Flash Strategy Radio Cards (Full ROM Packages)
        if (state.romType == RomPackageType.UNKNOWN || isFullRomPackage) {
            Text("Flash Strategy", style = MaterialTheme.typography.titleMedium)

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlashMode.entries.forEach { mode ->
                    val selected = state.flashMode == mode
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(enabled = !state.isRunning) { onModeChanged(mode) },
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) MiOrange.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) MiOrange else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = { if (!state.isRunning) onModeChanged(mode) }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(mode.title, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    text = mode.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (mode == FlashMode.CLEAN_ALL_AND_LOCK) StatusDanger
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // Auto-Reboot & Planned Script Actions Preview (also for a refused plan, to show why)
        if (state.romValid || state.plannedActions.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-Reboot After Flashing", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Reboots into system automatically when all steps finish",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = state.autoReboot,
                            onCheckedChange = { if (!state.isRunning) onAutoRebootChanged(it) }
                        )
                    }

                    warnings.take(5).forEach { warning ->
                        Text(
                            text = "⚠ $warning",
                            style = MaterialTheme.typography.bodySmall,
                            color = StatusWarning
                        )
                    }
                    if (warnings.size > 5) {
                        Text(
                            text = "... +${warnings.size - 5} more warnings (see all steps)",
                            style = MaterialTheme.typography.bodySmall,
                            color = StatusWarning
                        )
                    }

                    if (state.plannedActions.isNotEmpty()) {
                        TextButton(
                            onClick = { showActionPreview = !showActionPreview },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text(
                                if (showActionPreview) "Hide Script Sequence (${state.plannedActions.size})"
                                else "Preview Script Sequence (${state.plannedActions.size} steps)"
                            )
                        }
                        if (showActionPreview) {
                            state.plannedActions.take(20).forEachIndexed { idx, act ->
                                Text(
                                    text = "${idx + 1}. ${act.displayLabel()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (state.plannedActions.size > 20) {
                                TextButton(onClick = { showAllSteps = true }, contentPadding = PaddingValues(0.dp)) {
                                    Text("View all ${state.plannedActions.size} steps")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Live Partition Progress Card
        if (state.isRunning || state.isComplete || state.activityEvents.isNotEmpty()) {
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
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${state.currentPartition.ifBlank { "Idle" }} (${state.completedPartitions}/${state.totalPartitions})",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "${(state.progress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelLarge,
                            color = MiOrange
                        )
                    }
                    LinearProgressIndicator(
                        progress = { state.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(50))
                    )
                    TextButton(onClick = { showActivityDetails = !showActivityDetails }) {
                        Text(if (showActivityDetails) "Hide Flash Log" else "View Flash Log (${state.activityEvents.size})")
                    }
                    if (showActivityDetails) {
                        if (state.activityEvents.size > 25) {
                            TextButton(onClick = { showFullLog = true }, contentPadding = PaddingValues(0.dp)) {
                                Text("View all ${state.activityEvents.size} lines")
                            }
                        }
                        state.activityEvents.takeLast(25).forEach { event ->
                            Text(
                                text = "• $event",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        Button(
            onClick = {
                // Every write is confirmed with what it touches, keep-data flashes included.
                if (state.romValid && device.mode == ConnectionMode.FASTBOOT) {
                    showDestructiveConfirm = true
                } else {
                    onStartFlash()
                }
            },
            enabled = !state.isRunning && !state.isInspecting && !state.isRecoveryOtaWarning,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
        ) {
            Icon(Icons.Rounded.FlashOn, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    state.isRunning -> "Flashing ${device.codename}..."
                    state.romType == RomPackageType.SINGLE_IMAGE ->
                        if (state.singlePartitionName.isBlank()) "Choose a Partition" else "Flash ${state.singlePartitionName} Partition"
                    else -> "Start Flashing ROM"
                }
            )
        }

        if (state.isRunning) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { if (state.isPaused) onResumeFlash() else onPauseFlash() },
                    enabled = !cancelPressed,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (state.isPaused) "Resume" else "Pause")
                }
                OutlinedButton(
                    onClick = {
                        cancelPressed = true
                        onCancelFlash()
                    },
                    enabled = !cancelPressed,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (cancelPressed) "Cancelling…" else "Cancel")
                }
            }
        }
    }

    if (showAllSteps) {
        TextListDialog(
            title = "Script Sequence (${state.plannedActions.size} steps)",
            lines = warnings.map { "⚠ $it" } +
                state.plannedActions.mapIndexed { idx, act -> "${idx + 1}. ${act.displayLabel()}" },
            onDismiss = { showAllSteps = false }
        )
    }

    if (showFullLog) {
        TextListDialog(
            title = "Flash Log",
            lines = state.activityEvents,
            onDismiss = { showFullLog = false }
        )
    }

    if (showDestructiveConfirm) {
        MiAlertDialog(
            accent = StatusDanger,
            onDismissRequest = { showDestructiveConfirm = false },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
            title = {
                Text(
                    when {
                        state.romType == RomPackageType.SINGLE_IMAGE -> "Flash '${state.singlePartitionName}'?"
                        hasLockInPlan -> "Confirm Flash & Bootloader Lock"
                        else -> "Confirm ${state.flashMode.title}"
                    }
                )
            },
            text = {
                val written = state.plannedActions.filterIsInstance<FastbootAction.Flash>()
                val erased = state.plannedActions.filterIsInstance<FastbootAction.Erase>().map { it.partition }.distinct()
                val unverified = written.filter { it.disableVerity || it.disableVerification }.map { it.partition }.distinct()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        when {
                            state.romType == RomPackageType.SINGLE_IMAGE ->
                                "This will write ${state.selectedFileName} directly to partition '${state.singlePartitionName}' on ${device.codename}."
                            hasLockInPlan ->
                                "WARNING: This script runs `oem lock` / `flashing lock` and will re-lock the bootloader on ${device.codename}. Only proceed if the ROM region matches your device."
                            hasEraseOrWipeInPlan ->
                                "This operation erases userdata or wipes super partitions. Proceed flashing ${state.selectedFileName}?"
                            else ->
                                "${state.flashMode.subtitle}. Proceed flashing ${state.selectedFileName}?"
                        }
                    )
                    Text("Writes: ${written.map { it.partition }.distinct().joinToString(", ")}")
                    if (erased.isNotEmpty()) Text("Erases: ${erased.joinToString(", ")}")
                    if (unverified.isNotEmpty()) {
                        Text("Verified boot is disabled for: ${unverified.joinToString(", ")}", color = StatusWarning)
                    }
                    warnings.forEach { Text("⚠ $it", color = StatusWarning) }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDestructiveConfirm = false
                        onStartFlash()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)
                ) {
                    Text("Flash Now")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDestructiveConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

/** The complete step list or log; the dialog itself scrolls. */
@Composable
private fun TextListDialog(title: String, lines: List<String>, onDismiss: () -> Unit) {
    MiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                lines.forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

@Composable
private fun MetaBadge(label: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f))
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = color,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}
