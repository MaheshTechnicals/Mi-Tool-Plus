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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.data.model.AssistantTaskState
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess

@Composable
fun AssistantScreen(
    device: ConnectedDevice,
    state: AssistantTaskState,
    onRomSelected: (Uri, String) -> Unit,
    onStartSideload: () -> Unit,
    onCancelSideload: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            SectionHeader(
                title = "Mi Assistant",
                subtitle = "Flash official Recovery ROMs (.zip) with locked bootloader"
            )
        }

        StatusBanner(
            message = state.errorMessage ?: state.statusMessage,
            isError = state.errorMessage != null,
            isSuccess = state.isComplete
        )

        // How to enter Mi-Assistant Mode visual card
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("How to Enter Mi-Assistant Mode", style = MaterialTheme.typography.titleMedium)
                Text(
                    "1. Power off your Xiaomi phone completely.\n" +
                        "2. Hold Volume Up + Power until Mi Recovery opens.\n" +
                        "3. Select \"Connect with MiAssistant\" using Volume keys.\n" +
                        "4. Connect via USB OTG cable.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Recovery ROM Picker
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .clickable(enabled = !state.isRunning && !state.isInspecting) {
                    zipPicker.launch(arrayOf("application/zip", "*/*"))
                },
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, StatusSuccess.copy(alpha = 0.45f))
        ) {
            Row(
                modifier = Modifier.padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (state.isInspecting) {
                    CircularProgressIndicator(modifier = Modifier.size(30.dp), strokeWidth = 3.dp, color = StatusSuccess)
                } else {
                    Icon(Icons.Rounded.SystemUpdate, contentDescription = null, tint = StatusSuccess, modifier = Modifier.size(32.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.selectedRomName.ifBlank { "Select Official Recovery ROM (.zip)" },
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = if (state.romPackageInfo.isNotBlank()) state.romPackageInfo else "Device: ${device.codename}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(Icons.Rounded.ChevronRight, contentDescription = null)
            }
        }

        if (state.isRunning || state.isComplete) {
            LinearProgressIndicator(
                progress = { state.progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(50))
            )
        }

        Button(
            onClick = onStartSideload,
            enabled = !state.isRunning && !state.isInspecting,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(Icons.Rounded.UploadFile, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (state.isRunning) "Sideloading ROM..." else "Flash Recovery ROM")
        }

        if (state.isRunning) {
            OutlinedButton(
                onClick = onCancelSideload,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("Cancel Sideload")
            }
        }
    }
}
