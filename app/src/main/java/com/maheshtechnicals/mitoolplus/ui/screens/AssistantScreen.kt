package com.maheshtechnicals.mitoolplus.ui.screens

import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.core.MiAssistantClient
import com.maheshtechnicals.mitoolplus.data.model.AssistantTaskState
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.SideloadProtocolMode
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning

private data class PendingUtilityConfirm(
    val command: String,
    val title: String,
    val description: String,
    val isDestructive: Boolean
)

@Composable
fun AssistantScreen(
    device: ConnectedDevice,
    state: AssistantTaskState,
    onScanUsb: () -> Unit,
    onReadDeviceInfo: () -> Unit,
    onCheckAllowedRoms: () -> Unit,
    onSideloadModeChange: (SideloadProtocolMode) -> Unit,
    onRomSelected: (Uri, String) -> Unit,
    onStartSideload: () -> Unit,
    onCancelSideload: () -> Unit,
    onResolveErase: (Boolean) -> Unit = {},
    onOpenRomDownload: () -> Unit = {},
    onRunUtilityCommand: (command: String, label: String) -> Unit,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var pendingConfirm by remember { mutableStateOf<PendingUtilityConfirm?>(null) }
    var showLogs by remember { mutableStateOf(false) }
    var confirmCancel by remember { mutableStateOf(false) }
    // A recovery command (format, reboot) also sets isRunning but has no phase label: it cannot be cancelled.
    val isSideloading = state.isRunning && state.sideloadPhaseLabel.isNotBlank()
    val isCancelling = state.sideloadPhaseLabel == MiAssistantClient.CANCELLING_LABEL
    val isInstalling = state.sideloadPhaseLabel.contains("Install", ignoreCase = true)
    // The transfer may end while the dialog is open: it must not reappear over the next one.
    LaunchedEffect(isSideloading) { if (!isSideloading) confirmCancel = false }

    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val name = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
            } ?: "recovery_rom.zip"
            onRomSelected(uri, name)
        }
    }

    val isConnected = device.mode == ConnectionMode.MI_ASSISTANT

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            SectionHeader(
                title = "Mi Assistant",
                subtitle = "Mi-Recovery info, ROM verification, sideload, format & reboot tools"
            )
        }

        StatusBanner(
            message = state.errorMessage ?: state.statusMessage,
            isError = state.errorMessage != null,
            isSuccess = state.isComplete
        )

        // 1. Device Connection & Telemetry Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                1.dp,
                if (isConnected) StatusSuccess.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
            )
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (isConnected) Icons.Rounded.Usb else Icons.Rounded.UsbOff,
                            contentDescription = null,
                            tint = if (isConnected) StatusSuccess else MiOrange
                        )
                        Text(
                            text = if (isConnected) "Mi-Assistant Connected" else "Connect in Mi-Assistant Mode",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = (if (isConnected) StatusSuccess else StatusWarning).copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = if (isConnected) device.codename else "Waiting",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isConnected) StatusSuccess else StatusWarning,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                if (state.deviceInfo.isLoaded) {
                    val info = state.deviceInfo
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "${info.device.uppercase()} • ${info.version.ifBlank { "Mi-Recovery" }}",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "Branch: ${info.branch.ifBlank { "—" }} • Region: ${info.region.ifBlank { "—" }} • Zone: ${info.romZone}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "Codebase: ${info.codebase.ifBlank { "—" }} • SN: ${info.serialNumber.ifBlank { "—" }}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (info.recoveryVersion.isNotBlank()) {
                                Text(
                                    text = "Recovery v${info.recoveryVersion}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MiCyan
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        "1. Power off target Xiaomi phone.\n" +
                            "2. Hold Volume Up + Power until Mi Recovery opens.\n" +
                            "3. Select \"Connect with MiAssistant\" and plug via USB-C OTG.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onScanUsb,
                        enabled = !state.isRunning,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Scan USB")
                    }
                    OutlinedButton(
                        onClick = onReadDeviceInfo,
                        enabled = !state.isRunning && !state.isLoadingInfo,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (state.isLoadingInfo) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.PermDeviceInformation, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Read Info")
                    }
                }
            }
        }

        // 2. Allowed Official ROMs Finder (`miotaV3.php`)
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
                        Text("Permitted Official ROMs", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Queries update.miui.com for signed Recovery ROMs accepted on this locked/unlocked device",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                OutlinedButton(
                    onClick = onCheckAllowedRoms,
                    enabled = !state.isRunning && !state.isCheckingRoms,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (state.isCheckingRoms) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.TravelExplore, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isCheckingRoms) "Querying Xiaomi Server..." else "Check Allowed Official ROMs")
                }

                if (state.allowedRoms.isNotEmpty()) {
                    state.allowedRoms.forEach { rom ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(rom.version.ifBlank { rom.filename }, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        "${rom.filename} • MD5 ${rom.md5.take(10)}...${if (rom.eraseRequired) " • Wipe Data" else ""}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("Xiaomi ROM URL", rom.downloadUrl))
                                        onShowMessage("Copied ROM download URL")
                                    }
                                ) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy Download URL")
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Recovery ROM Sideload Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, StatusSuccess.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Sideload Recovery ROM (.zip)", style = MaterialTheme.typography.titleMedium)

                // Protocol Mode Selector
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SideloadProtocolMode.entries.forEach { mode ->
                        val selected = state.sideloadMode == mode
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !state.isRunning) { onSideloadModeChange(mode) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (selected) MiOrange.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            border = BorderStroke(
                                1.dp,
                                if (selected) MiOrange else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                RadioButton(selected = selected, onClick = { if (!state.isRunning) onSideloadModeChange(mode) })
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(mode.label, style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        mode.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                // File Picker Box
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(enabled = !state.isRunning && !state.isInspecting) {
                            zipPicker.launch(arrayOf("application/zip", "*/*"))
                        },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (state.isInspecting) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp, color = StatusSuccess)
                        } else {
                            Icon(Icons.Rounded.SystemUpdate, contentDescription = null, tint = StatusSuccess, modifier = Modifier.size(30.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = state.selectedRomName.ifBlank { "Pick Official Recovery ROM (.zip)" },
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = state.romPackageInfo.ifBlank { "Tap to browse .zip packages" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (state.romMetadataSummary.isNotBlank()) {
                                Text(
                                    text = state.romMetadataSummary,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MiCyan
                                )
                            }
                        }
                        Icon(Icons.Rounded.ChevronRight, contentDescription = null)
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val enabled = !state.isRunning && !state.isInspecting
                    OutlinedButton(
                        onClick = { zipPicker.launch(arrayOf("application/zip", "*/*")) },
                        enabled = enabled, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Rounded.FolderOpen, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Pick File", maxLines = 1)
                    }
                    Button(
                        onClick = onOpenRomDownload,
                        enabled = enabled, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Rounded.Download, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Download", maxLines = 1)
                    }
                }

                if (isSideloading || state.isComplete) {
                    val blindInstall = !state.isComplete && isInstalling &&
                        state.sideloadMode == SideloadProtocolMode.STANDARD_AOSP
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = state.sideloadPhaseLabel.ifBlank { "Transferring" },
                                style = MaterialTheme.typography.labelMedium,
                                color = MiCyan
                            )
                            Text(
                                text = if (blindInstall) "…" else "${(state.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelLarge,
                                color = MiOrange
                            )
                        }
                        val barModifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(50))
                        if (blindInstall) LinearProgressIndicator(modifier = barModifier)
                        else LinearProgressIndicator(progress = { state.progress }, modifier = barModifier)
                    }
                }

                Button(
                    onClick = onStartSideload,
                    enabled = !state.isRunning && !state.isInspecting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                ) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            isCancelling -> "Cancelling..."
                            state.isRunning -> "Sideloading in Progress..."
                            state.sideloadMode == SideloadProtocolMode.OFFICIAL_VALIDATED -> "Verify & Flash Recovery ROM"
                            else -> "Start ADB Sideload"
                        }
                    )
                }

                if (isSideloading) {
                    OutlinedButton(
                        onClick = { confirmCancel = true },
                        enabled = !isCancelling,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(if (isCancelling) "Cancelling..." else "Cancel Sideload")
                    }
                }
            }
        }

        // 4. Recovery Wipe & Power Utilities
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Recovery Format & Reboot Tools", style = MaterialTheme.typography.titleMedium)

                Text("Format / Wipe (Confirmed)", style = MaterialTheme.typography.labelMedium, color = StatusDanger)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        Triple("format-data:", "Format Data", "Erases user data (/data) on the device."),
                        Triple("format-cache:", "Format Cache", "Clears recovery cache partition."),
                        Triple("format-storage:", "Format Storage", "Erases internal storage (photos, downloads, files)."),
                        Triple("format-data-storage:", "Format All", "Erases BOTH user data and internal storage.")
                    ).forEach { (cmd, title, desc) ->
                        OutlinedButton(
                            onClick = {
                                pendingConfirm = PendingUtilityConfirm(
                                    command = cmd,
                                    title = title,
                                    description = "$desc This action cannot be undone.",
                                    isDestructive = true
                                )
                            },
                            enabled = !state.isRunning && isConnected,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(title)
                        }
                    }
                }

                Text("Reboot / Power Targets", style = MaterialTheme.typography.labelMedium, color = MiCyan)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "reboot:" to "System",
                        "reboot:recovery" to "Recovery",
                        "reboot:fastboot" to "FastbootD",
                        "reboot:bootloader" to "Bootloader",
                        "shutdown:" to "Shutdown"
                    ).forEach { (cmd, label) ->
                        FilledTonalButton(
                            onClick = { onRunUtilityCommand(cmd, "Reboot $label") },
                            enabled = !state.isRunning && isConnected,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(label)
                        }
                    }
                }
            }
        }

        // 5. Activity Log
        if (state.activityLogs.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Mi-Assistant Log (${state.activityLogs.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MiCyan
                        )
                        TextButton(onClick = { showLogs = !showLogs }) {
                            Text(if (showLogs) "Hide" else "Show")
                        }
                    }
                    AnimatedVisibility(visible = showLogs) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            state.activityLogs.takeLast(15).forEach { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmCancel && isSideloading && !isCancelling) {
        MiAlertDialog(
            accent = StatusDanger,
            onDismissRequest = { confirmCancel = false },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
            title = { Text(if (isInstalling) "Stop while the phone is installing?" else "Cancel this sideload?") },
            text = {
                Text(
                    if (isInstalling) {
                        "The phone is writing the update. Stopping now can leave it unable to boot until a ROM is " +
                            "flashed again. Keep the cable connected and let it finish unless you are sure."
                    } else {
                        "The transfer stops and you have to start it again from the beginning."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmCancel = false
                        onCancelSideload()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)
                ) { Text(if (isInstalling) "Stop anyway" else "Cancel sideload") }
            },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep going") } }
        )
    }

    state.eraseConfirm?.let { e ->
        MiAlertDialog(
            accent = StatusDanger,
            onDismissRequest = { onResolveErase(false) },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
            title = { Text("This update may erase your data") },
            text = {
                Text(
                    "Xiaomi's server says installing ${e.romName.ifBlank { "this package" }} on ${e.deviceCodename.takeIf { it != "—" } ?: "this phone"} " +
                        "may erase user data (server flag: ${e.eraseFlag}). Back up first. Nothing has been sent to the phone yet."
                )
            },
            confirmButton = {
                Button(onClick = { onResolveErase(true) }, colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)) { Text("Continue anyway") }
            },
            dismissButton = { TextButton(onClick = { onResolveErase(false) }) { Text("Cancel") } }
        )
    }

    pendingConfirm?.let { item ->
        MiAlertDialog(
            accent = StatusDanger,
            onDismissRequest = { pendingConfirm = null },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
            title = { Text("Confirm ${item.title}") },
            text = { Text(item.description) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingConfirm = null
                        onRunUtilityCommand(item.command, item.title)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)
                ) {
                    Text("Execute")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
