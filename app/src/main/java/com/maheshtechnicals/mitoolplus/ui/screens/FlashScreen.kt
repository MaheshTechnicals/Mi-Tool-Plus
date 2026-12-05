package com.maheshtechnicals.mitoolplus.ui.screens

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.FlashTaskState
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger

@Composable
fun FlashScreen(
    device: ConnectedDevice,
    state: FlashTaskState,
    onRomSelected: (Uri, String) -> Unit,
    onModeChanged: (FlashMode) -> Unit,
    onStartFlash: () -> Unit,
    onCancelFlash: () -> Unit
) {
    val context = LocalContext.current
    var showActivityDetails by remember { mutableStateOf(false) }
    var showDestructiveConfirm by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val name = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
            } ?: uri.lastPathSegment ?: "fastboot_rom.tgz"
            onRomSelected(uri, name)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        SectionHeader(
            title = "Mi Flash",
            subtitle = "Flash Xiaomi Fastboot ROMs (.tgz) cleanly over USB OTG"
        )

        StatusBanner(
            message = state.errorMessage ?: state.statusMessage,
            isError = state.errorMessage != null,
            isSuccess = state.isComplete
        )

        // ROM File Picker Card
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .clickable(enabled = !state.isRunning && !state.isInspecting) {
                    filePicker.launch(arrayOf("*/*"))
                },
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MiCyan.copy(alpha = 0.45f))
        ) {
            Row(
                modifier = Modifier.padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (state.isInspecting) {
                    CircularProgressIndicator(modifier = Modifier.size(32.dp), strokeWidth = 3.dp, color = MiCyan)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.FolderZip,
                        contentDescription = null,
                        tint = MiCyan,
                        modifier = Modifier.size(34.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.selectedFileName.ifBlank { "Choose Fastboot ROM (.tgz)" },
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = when {
                            state.isInspecting -> "Scanning TAR/GZIP archive..."
                            state.romValid -> "${state.detectedSteps.size} partitions ready • Tap to change"
                            state.selectedFileName.isBlank() -> "Tap to browse internal storage"
                            else -> "Tap to change ROM package"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(Icons.Rounded.ChevronRight, contentDescription = null)
            }
        }

        // Flash Mode Radio Cards
        Text("Flash Strategy", style = MaterialTheme.typography.titleMedium)

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlashMode.entries.forEach { mode ->
                val selected = state.flashMode == mode
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(enabled = !state.isRunning) { onModeChanged(mode) },
                    shape = RoundedCornerShape(18.dp),
                    color = if (selected) MiOrange.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        width = if (selected) 1.5.dp else 1.dp,
                        color = if (selected) MiOrange else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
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
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (mode == FlashMode.CLEAN_ALL_AND_LOCK) StatusDanger
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Live Partition Progress Card
        if (state.isRunning || state.isComplete) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Partition: ${state.currentPartition}",
                            style = MaterialTheme.typography.titleMedium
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
                        Text(if (showActivityDetails) "Hide Step Details" else "View Step Details")
                    }
                    if (showActivityDetails) {
                        state.activityEvents.forEach { event ->
                            Text(
                                text = "• $event",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        Button(
            onClick = {
                if (state.flashMode.isDestructive && state.romValid && device.mode == ConnectionMode.FASTBOOT) {
                    showDestructiveConfirm = true
                } else {
                    onStartFlash()
                }
            },
            enabled = !state.isRunning && !state.isInspecting,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(Icons.Rounded.FlashOn, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (state.isRunning) "Flashing ${device.codename}..." else "Start Flashing ROM")
        }

        if (state.isRunning) {
            OutlinedButton(
                onClick = onCancelFlash,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("Cancel Flashing")
            }
        }
    }

    if (showDestructiveConfirm) {
        AlertDialog(
            onDismissRequest = { showDestructiveConfirm = false },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
            title = { Text("Confirm ${state.flashMode.title}") },
            text = {
                Text("${state.flashMode.subtitle}. Proceed flashing ${state.selectedFileName}?")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDestructiveConfirm = false
                        onStartFlash()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)
                ) {
                    Text("Flash ROM")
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
