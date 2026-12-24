package com.maheshtechnicals.mitoolplus.universal.ui

import androidx.compose.runtime.saveable.rememberSaveable
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import com.maheshtechnicals.mitoolplus.universal.vm.CommandRunStatus
import com.maheshtechnicals.mitoolplus.universal.vm.UniversalViewModel
import java.util.Locale


@Composable
fun ToolsTab(
    viewModel: UniversalViewModel,
    onShowHelp: (UniversalHelpTopic) -> Unit,
    onMessage: (String) -> Unit,
    onStartServiceNotice: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isLogExpanded by viewModel.isLogExpanded.collectAsState()
    val isFormattingData by viewModel.isFormattingData.collectAsState()
    val isGrabbingLogs by viewModel.isGrabbingLogs.collectAsState()
    val grabLogsPercent by viewModel.grabLogsProgressPercent.collectAsState()
    val grabLogsStatus by viewModel.grabLogsStatusText.collectAsState()
    val lastGrabbedLogName by viewModel.lastGrabbedLogName.collectAsState()
    val fastbootMode by viewModel.fastbootMode.collectAsState()
    val deviceInfo by viewModel.deviceInfo.collectAsState()
    val cmdState by viewModel.commandRunnerState.collectAsState()

    var commandText by rememberSaveable { mutableStateOf("") }
    val isGlobalBusy by viewModel.isGlobalBusy.collectAsState()
    var showAttachPicker by remember { mutableStateOf(false) }
    var pendingDangerCmd by remember { mutableStateOf<String?>(null) }
    var showEdlConfirm by remember { mutableStateOf(false) }
    var showFormatConfirm by remember { mutableStateOf(false) }
    var tryRootForLogs by remember { mutableStateOf(false) }
    var pendingSlotSwitch by remember { mutableStateOf<String?>(null) }

    val safAttachPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { viewModel.attachCommandFile(it) }
    }

    val isAdb = fastbootMode.isAdbConnected
    val currentSlot = deviceInfo?.currentSlot?.lowercase(Locale.US)

    fun dispatchCommand(raw: String) {
        val trimmed = raw.trim()
        // Keyboard Send and the preset chips must not queue a second command behind a running one (audit E15).
        if (trimmed.isEmpty() || cmdState.status == CommandRunStatus.RUNNING) return
        // In ADB mode "adb " is optional, so bare text is judged as a shell command too (G-14).
        if (com.maheshtechnicals.mitoolplus.universal.fastboot.CommandPolicy.isDestructive(trimmed, adbMode = isAdb)) {
            pendingDangerCmd = trimmed
        } else {
            viewModel.executeCustomCommand(trimmed)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Custom Command Runner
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
                    Text("Custom Fastboot / ADB Runner", style = MaterialTheme.typography.titleMedium)
                    FeatureHelpIconButton(UniversalHelpTopic.COMMAND_RUNNER, onShowHelp)
                }

                OutlinedTextField(
                    value = commandText,
                    onValueChange = { commandText = it },
                    label = { Text(if (isAdb) "e.g. adb shell getprop ro.product.device" else "e.g. fastboot getvar all") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { dispatchCommand(commandText) }),
                    trailingIcon = {
                        IconButton(
                            onClick = { dispatchCommand(commandText) },
                            enabled = commandText.isNotBlank() && cmdState.status != CommandRunStatus.RUNNING
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Run", tint = MiOrange)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (cmdState.status == CommandRunStatus.RUNNING) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = MiOrange)
                    OutlinedButton(
                        onClick = viewModel::cancelTerminalCommand,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("Cancel command") }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val quickCmds = if (isAdb) {
                        listOf("getprop ro.product.model", "getprop ro.build.version.release", "dumpsys battery")
                    } else {
                        listOf("getvar all", "getvar current-slot", "getvar unlocked")
                    }
                    quickCmds.forEach { preset ->
                        AssistChip(
                            onClick = {
                                commandText = preset
                                dispatchCommand(preset)
                            },
                            label = { Text(preset, fontFamily = FontFamily.Monospace) }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { showAttachPicker = true },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.AttachFile, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(cmdState.attachedName.ifBlank { "Attach File" })
                    }
                    if (cmdState.attachedName.isNotBlank()) {
                        TextButton(onClick = viewModel::clearAttachedCommandFile) { Text("Detach") }
                    }
                    Spacer(Modifier.weight(1f))
                    if (cmdState.terminalLines.isNotEmpty()) {
                        TextButton(onClick = viewModel::clearCommandTerminal) { Text("Clear Output") }
                    }
                }

                if (cmdState.terminalLines.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            cmdState.terminalLines.takeLast(14).forEach { line ->
                                Text(
                                    text = line,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (line.startsWith("[ERROR]")) StatusDanger else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }

        // Reboot Matrix Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Power & Reboot Modes", style = MaterialTheme.typography.titleMedium)
                val rebootEnabled = (fastbootMode.isBootloaderOrFastbootd || fastbootMode.isAdbConnected) && !isGlobalBusy
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { viewModel.rebootDevice("") },
                        enabled = rebootEnabled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("System") }
                    OutlinedButton(
                        onClick = { viewModel.rebootDevice("bootloader") },
                        enabled = rebootEnabled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("Bootloader") }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { viewModel.rebootDevice("fastboot") },
                        enabled = rebootEnabled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("FastbootD") }
                    OutlinedButton(
                        onClick = { viewModel.rebootDevice("recovery") },
                        enabled = rebootEnabled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("Recovery") }
                    OutlinedButton(
                        onClick = { showEdlConfirm = true },
                        enabled = rebootEnabled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("EDL") }
                }
            }
        }

        // Active Slot & Format Data Row
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Active A/B Slot", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilledTonalButton(
                        onClick = { pendingSlotSwitch = "a" },
                        enabled = fastbootMode.isBootloaderOrFastbootd && !isGlobalBusy,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(if (currentSlot == "a") "Slot A (Active)" else "Switch to Slot A")
                    }
                    FilledTonalButton(
                        onClick = { pendingSlotSwitch = "b" },
                        enabled = fastbootMode.isBootloaderOrFastbootd && !isGlobalBusy,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(if (currentSlot == "b") "Slot B (Active)" else "Switch to Slot B")
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Format / Erase Userdata", style = MaterialTheme.typography.titleSmall, color = StatusDanger)
                        Text(
                            text = "Permanently wipes apps, accounts, and encryption metadata",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FeatureHelpIconButton(UniversalHelpTopic.FORMAT_DATA, onShowHelp)
                }
                OutlinedButton(
                    onClick = { showFormatConfirm = true },
                    enabled = fastbootMode.isBootloaderOrFastbootd && !isFormattingData && !isGlobalBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDanger),
                    border = BorderStroke(1.dp, StatusDanger.copy(alpha = 0.6f))
                ) {
                    Icon(Icons.Rounded.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (isFormattingData) "Formatting Userdata..." else "Format Data")
                }
            }
        }

        // Diagnostic Logs Capture Card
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
                    Text("Device Diagnostic Bundle", style = MaterialTheme.typography.titleMedium)
                    FeatureHelpIconButton(UniversalHelpTopic.GRAB_LOGS, onShowHelp)
                }

                if (fastbootMode.isAdbConnected) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("Try root (su) for extra logs", Modifier.weight(1f))
                        Switch(checked = tryRootForLogs, onCheckedChange = { tryRootForLogs = it }, enabled = !isGrabbingLogs)
                    }
                }

                if (isGrabbingLogs) {
                    LinearProgressIndicator(
                        progress = { (grabLogsPercent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = MiCyan
                    )
                    Text(grabLogsStatus, style = MaterialTheme.typography.bodySmall, color = MiCyan)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (isGrabbingLogs) {
                                viewModel.cancelGrabDeviceLogs()
                            } else {
                                onStartServiceNotice("Grabbing Device Logs")
                                viewModel.grabDeviceLogs(tryRoot = tryRootForLogs)
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = if (isGrabbingLogs) Icons.Rounded.Stop else Icons.Rounded.BugReport,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (isGrabbingLogs) "Cancel" else "Grab Device Logs")
                    }
                    if (!lastGrabbedLogName.isNullOrBlank()) {
                        OutlinedButton(
                            onClick = viewModel::shareGrabbedLogs,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Share ZIP")
                        }
                    }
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

    if (showAttachPicker) {
        UniversalFilePickerDialog(
            title = "Attach File for Command",
            subtitle = "Attached file swaps filename tokens in your fastboot/adb command",
            filter = UniversalPickerFilter.IMAGE_OR_FILE,
            onDismiss = { showAttachPicker = false },
            onFilePicked = { file -> viewModel.attachCommandFile(file) },
            onFallbackSafDocument = { safAttachPicker.launch(arrayOf("*/*")) }
        )
    }

    pendingDangerCmd?.let { cmd ->
        DestructiveConfirmDialog(
            title = "Confirm Sensitive Command",
            message = "The command '$cmd' can wipe data or lock your bootloader. Verify bootloader/AVB state before proceeding.",
            confirmLabel = "Execute Command",
            requireAcknowledgeCheck = true,
            onDismiss = { pendingDangerCmd = null },
            onConfirm = { viewModel.executeCustomCommand(cmd, confirmedDestructive = true) }
        )
    }

    pendingSlotSwitch?.let { slot ->
        DestructiveConfirmDialog(
            title = "Switch Active Slot to ${slot.uppercase(Locale.US)}",
            message = "Ensure Slot ${slot.uppercase(Locale.US)} contains valid boot/system images before rebooting.",
            confirmLabel = "Set Slot ${slot.uppercase(Locale.US)}",
            onDismiss = { pendingSlotSwitch = null },
            onConfirm = { viewModel.setActiveSlot(slot) }
        )
    }

    if (showEdlConfirm) {
        DestructiveConfirmDialog(
            title = "Confirm EDL Reboot",
            message = "The phone's screen will go black and it can look dead. This app cannot talk to EDL (9008): getting out needs a PC tool or the right button combination. Continue only if you know how to recover.",
            confirmLabel = "Reboot to EDL",
            requireAcknowledgeCheck = true,
            onDismiss = { showEdlConfirm = false },
            onConfirm = { viewModel.rebootDevice("edl", confirmedDestructive = true) }
        )
    }

    if (showFormatConfirm) {
        DestructiveConfirmDialog(
            title = "Confirm Format Data",
            message = "This erases userdata, metadata, and cache. Apps, photos, and encrypted data will be lost.",
            confirmLabel = "Format Userdata",
            requireAcknowledgeCheck = true,
            onDismiss = { showFormatConfirm = false },
            onConfirm = { viewModel.formatData(confirmed = true) }
        )
    }
}
