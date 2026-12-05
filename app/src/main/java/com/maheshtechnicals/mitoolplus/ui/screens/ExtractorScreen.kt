package com.maheshtechnicals.mitoolplus.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.data.model.ExtractorState
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner

@Composable
fun ExtractorScreen(
    state: ExtractorState,
    onUrlChange: (String) -> Unit,
    onSearchChange: (String) -> Unit,
    onInspect: () -> Unit,
    onSelectEntry: (String) -> Unit,
    onExtractToUri: (Uri) -> Unit,
    onBack: () -> Unit
) {
    val selectedEntry = state.entries.firstOrNull { it.isSelected }
    val keyboardController = LocalSoftwareKeyboardController.current

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) onExtractToUri(uri)
    }

    val filtered = state.entries.filter {
        state.searchQuery.isBlank() || it.fileName.contains(state.searchQuery, ignoreCase = true)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            SectionHeader(
                title = "Firmware Extractor",
                subtitle = "Extract boot.img & files directly from remote ROM URLs"
            )
        }

        StatusBanner(
            message = state.errorMessage ?: state.statusMessage,
            isError = state.errorMessage != null
        )

        OutlinedTextField(
            value = state.romUrl,
            onValueChange = onUrlChange,
            label = { Text("Remote Firmware ZIP URL") },
            placeholder = { Text("https://bigota.d.miui.com/.../rom.zip") },
            singleLine = true,
            trailingIcon = {
                if (state.romUrl.isNotEmpty()) {
                    IconButton(onClick = { onUrlChange("") }) {
                        Icon(Icons.Rounded.Clear, contentDescription = "Clear URL")
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        )

        Button(
            onClick = {
                keyboardController?.hide()
                onInspect()
            },
            enabled = !state.isInspecting && !state.isExtracting,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        ) {
            if (state.isInspecting) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(if (state.isInspecting) "Inspecting Remote Archive..." else "Inspect Remote ZIP")
        }

        if (state.isExtracting) {
            LinearProgressIndicator(
                progress = { state.extractProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(50))
            )
        }

        if (state.entries.isNotEmpty()) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onSearchChange,
                leadingIcon = { Icon(Icons.Rounded.FilterList, contentDescription = null) },
                placeholder = { Text("Filter files (e.g. boot.img, vbmeta)") },
                singleLine = true,
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchChange("") }) {
                            Icon(Icons.Rounded.Clear, contentDescription = "Clear filter")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            )

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filtered, key = { it.fileName }) { entry ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(enabled = !state.isExtracting) {
                                keyboardController?.hide()
                                onSelectEntry(entry.fileName)
                            },
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            if (entry.isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            RadioButton(
                                selected = entry.isSelected,
                                onClick = {
                                    if (!state.isExtracting) {
                                        keyboardController?.hide()
                                        onSelectEntry(entry.fileName)
                                    }
                                }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(entry.fileName, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    text = "Size: ${FormatUtils.formatBytes(entry.uncompressedSize)} (Compressed: ${FormatUtils.formatBytes(entry.compressedSize)})",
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
                    keyboardController?.hide()
                    val defaultName = selectedEntry?.fileName?.substringAfterLast("/") ?: "extracted.bin"
                    saveLauncher.launch(defaultName)
                },
                enabled = selectedEntry != null && !state.isExtracting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.Download, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (selectedEntry != null) "Extract ${selectedEntry.fileName.substringAfterLast("/")}"
                    else "Select a File to Extract"
                )
            }
        }
    }
}
