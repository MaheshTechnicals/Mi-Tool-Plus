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
import com.maheshtechnicals.mitoolplus.universal.fastboot.AdbSideloadState
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import com.maheshtechnicals.mitoolplus.universal.vm.UniversalViewModel
import java.util.Locale

@Composable
fun SideloadTab(
    viewModel: UniversalViewModel,
    onShowHelp: (UniversalHelpTopic) -> Unit,
    onOpenMiAssistant: () -> Unit,
    onMessage: (String) -> Unit,
    onStartServiceNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val zipUri by viewModel.sideloadZipUri.collectAsState()
    val zipName by viewModel.sideloadZipName.collectAsState()
    val zipSize by viewModel.sideloadZipSize.collectAsState()
    val isSideloading by viewModel.isSideloading.collectAsState()
    val fastbootMode by viewModel.fastbootMode.collectAsState()
    val isLogExpanded by viewModel.isLogExpanded.collectAsState()
    val progress by viewModel.sideloadProgress.collectAsState()

    var showZipPicker by remember { mutableStateOf(false) }
    var showClearZip by remember { mutableStateOf(false) }
    var showStartConfirm by remember { mutableStateOf(false) }
    var showCancelConfirm by remember { mutableStateOf(false) }
    val isGlobalBusy by viewModel.isGlobalBusy.collectAsState()

    val safZipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { viewModel.setSideloadZip(it) }
    }

    val isSideloadReady = fastbootMode == FastbootMode.ADB_SIDELOAD
    val canSwitch = (fastbootMode.isAdbConnected || fastbootMode.isBootloaderOrFastbootd) && !isSideloading && !isGlobalBusy

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "For locked Xiaomi Stock Recovery (miotaV3), use Mi Assistant.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onOpenMiAssistant) {
                    Text("Open Mi Assistant")
                }
            }
        }

        // Readiness & Mode Switching Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                1.dp,
                (if (isSideloadReady) StatusSuccess else MaterialTheme.colorScheme.outline).copy(alpha = 0.5f)
            )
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
                    Text("Universal ADB Sideload", style = MaterialTheme.typography.titleMedium)
                    FeatureHelpIconButton(UniversalHelpTopic.ADB_SIDELOAD, onShowHelp)
                }

                StatusBanner(
                    message = when {
                        isSideloadReady -> "ADB Sideload interface detected — ready to stream update ZIP."
                        fastbootMode == FastbootMode.ADB -> "Device is booted in Android ADB. Reboot to recovery / sideload to stream a ZIP."
                        fastbootMode.isBootloaderOrFastbootd -> "Device is in Fastboot mode. Switch to Recovery and enter ADB Sideload."
                        else -> "Put your recovery (TWRP, OrangeFox, LineageOS Recovery) into ADB Sideload mode and connect USB."
                    },
                    isSuccess = isSideloadReady
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = viewModel::enterAdbSideloadMode,
                        enabled = canSwitch && fastbootMode != FastbootMode.ADB_SIDELOAD,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Enter Sideload Mode", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { viewModel.rebootDevice("") },
                        enabled = canSwitch,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Reboot System", maxLines = 1)
                    }
                }
            }
        }

        // ZIP Selection & Stream Card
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
                    Text("Recovery Flashable ZIP", style = MaterialTheme.typography.titleMedium)
                    if (zipUri != null && !isSideloading) {
                        IconButton(onClick = { showClearZip = true }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Clear ZIP")
                        }
                    }
                }

                OutlinedButton(
                    onClick = { showZipPicker = true },
                    enabled = !isSideloading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (zipName.isNullOrBlank()) "Choose Recovery .zip"
                        else "${zipName} (${viewModel.formatBytes(zipSize)})",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (progress.state != AdbSideloadState.IDLE) {
                    val statusTint = when (progress.state) {
                        AdbSideloadState.COMPLETED -> StatusSuccess
                        AdbSideloadState.FAILED -> StatusDanger
                        AdbSideloadState.CANCELLED -> StatusWarning
                        else -> MiCyan
                    }
                    // Once everything is sent the recovery reports nothing: no percentage to show for the install (C-14).
                    if (progress.state == AdbSideloadState.INSTALLING_ON_DEVICE) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = statusTint)
                    } else LinearProgressIndicator(
                        progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = statusTint
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(progress.statusMessage, style = MaterialTheme.typography.bodySmall, color = statusTint)
                        if (progress.speedMbPerSec > 0.0) {
                            Text(
                                text = String.format(Locale.US, "%.1f MB/s", progress.speedMbPerSec),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelMedium,
                                color = StatusSuccess
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (isSideloading) {
                        OutlinedButton(
                            onClick = { showCancelConfirm = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDanger),
                            border = BorderStroke(1.dp, StatusDanger.copy(alpha = 0.6f))
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Cancel Sideload")
                        }
                    } else {
                        Button(
                            onClick = { showStartConfirm = true },
                            enabled = zipUri != null && isSideloadReady,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                        ) {
                            Icon(Icons.Rounded.SystemUpdate, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (isSideloadReady) "Start ADB Sideload" else "Waiting for ADB Sideload Mode",
                                fontWeight = FontWeight.Bold
                            )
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

    if (showStartConfirm) {
        ConfirmRemoveDialog(
            title = "Start ADB sideload?",
            message = "\"${zipName.ifBlank { "Selected ZIP" }}\" (${viewModel.formatBytes(zipSize)}) will be sent to the phone in recovery. " +
                "Do not unplug the cable until it finishes. A package that does not match the phone's build can fail part-way " +
                "or require a data wipe.",
            confirmLabel = "Start sideload",
            dismissLabel = "Not now",
            onConfirm = {
                showStartConfirm = false
                viewModel.startAdbSideload()
            },
            onDismiss = { showStartConfirm = false }
        )
    }
    if (showCancelConfirm) {
        ConfirmRemoveDialog(
            title = "Stop the sideload?",
            message = "The package is only partly installed. Stopping now can leave the phone needing a new sideload or a factory reset.",
            confirmLabel = "Stop sideload",
            dismissLabel = "Keep going",
            onConfirm = {
                showCancelConfirm = false
                viewModel.cancelAdbSideload()
            },
            onDismiss = { showCancelConfirm = false }
        )
    }

    if (showClearZip) {
        ConfirmRemoveDialog(
            title = "Remove this ZIP?",
            message = "\"${zipName.ifBlank { "Selected ZIP" }}\" will be unselected. The original file is not touched.",
            onConfirm = {
                showClearZip = false
                viewModel.clearSideloadZip()
            },
            onDismiss = { showClearZip = false }
        )
    }

    if (showZipPicker) {
        UniversalFilePickerDialog(
            title = "Select Sideload ZIP",
            subtitle = "Choose a recovery ZIP package (ROM, Magisk, GApps, OTA)",
            filter = UniversalPickerFilter.ZIP_ARCHIVE,
            onDismiss = { showZipPicker = false },
            onFilePicked = { file -> viewModel.setSideloadZip(Uri.fromFile(file)) },
            onFallbackSafDocument = { safZipPicker.launch(arrayOf("application/zip", "*/*")) }
        )
    }
}
