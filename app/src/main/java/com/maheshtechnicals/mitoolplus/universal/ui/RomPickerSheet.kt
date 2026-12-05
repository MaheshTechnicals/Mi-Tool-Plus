package com.maheshtechnicals.mitoolplus.universal.ui

import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.maheshtechnicals.mitoolplus.universal.util.StorageRootOption
import com.maheshtechnicals.mitoolplus.universal.util.StorageVolumeHelper
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class UniversalPickerFilter {
    ROM_OR_FOLDER,
    ZIP_ARCHIVE,
    IMAGE_OR_FILE
}

private data class BrowserFileEntry(
    val file: File,
    val name: String,
    val isDir: Boolean,
    val isArchive: Boolean,
    val isImg: Boolean,
    val isScript: Boolean,
    val sizeLabel: String
)

private data class DirectoryScanResult(
    val entries: List<BrowserFileEntry>,
    val imageCount: Int,
    val hasScript: Boolean
)

private fun hasAllFilesAccess(context: android.content.Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }
}

private fun formatEntrySize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) String.format(Locale.US, "%.2f GB", mb / 1024.0)
    else if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb)
    else "${(bytes / 1024L).coerceAtLeast(1L)} KB"
}

@Composable
fun UniversalFilePickerDialog(
    title: String,
    subtitle: String,
    filter: UniversalPickerFilter,
    onDismiss: () -> Unit,
    onFilePicked: (File) -> Unit,
    onFolderPicked: ((File) -> Unit)? = null,
    onFallbackSafDocument: () -> Unit,
    onFallbackSafFolder: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasPermission by remember { mutableStateOf(hasAllFilesAccess(context)) }
    val storageRoots = remember(hasPermission) {
        buildList {
            val phoneDir = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            if (phoneDir != null && phoneDir.exists()) {
                add(
                    StorageRootOption(
                        id = "primary",
                        label = "Phone Storage",
                        isRemovable = false,
                        isSdCard = false,
                        dir = phoneDir
                    )
                )
            }
            addAll(StorageVolumeHelper.discoverRemovableStorageRoots(context))
        }
    }
    var currentDir by remember {
        mutableStateOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                ?.takeIf { it.exists() && it.canRead() }
                ?: storageRoots.firstOrNull()?.dir
                ?: Environment.getExternalStorageDirectory()
        )
    }
    var scanResult by remember { mutableStateOf(DirectoryScanResult(emptyList(), 0, false)) }
    var isScanning by remember { mutableStateOf(false) }

    val legacyPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasPermission = hasAllFilesAccess(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPermission = hasAllFilesAccess(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(currentDir, hasPermission, filter) {
        if (!hasPermission) return@LaunchedEffect
        isScanning = true
        scanResult = withContext(Dispatchers.IO) {
            val listed = currentDir.listFiles()?.toList().orEmpty()
            var imageCnt = 0
            var foundScript = false
            val items = listed.mapNotNull { file ->
                val name = file.name
                if (name.startsWith(".")) return@mapNotNull null
                val lower = name.lowercase(Locale.US)
                val isDir = file.isDirectory
                val isArchive = !isDir && (lower.endsWith(".zip") || lower.endsWith(".tgz") || lower.endsWith(".tar.gz"))
                val isImg = !isDir && (lower.endsWith(".img") || lower.endsWith(".bin") || lower.endsWith(".mbn") || lower.endsWith(".elf"))
                val isScript = !isDir && (lower.endsWith(".bat") || lower.endsWith(".sh") || lower == "flash_info.txt" || lower == "android-info.txt")

                if (isImg) imageCnt++
                if (isScript) foundScript = true

                val visible = when (filter) {
                    UniversalPickerFilter.ROM_OR_FOLDER -> isDir || isArchive || isImg || isScript
                    UniversalPickerFilter.ZIP_ARCHIVE -> isDir || lower.endsWith(".zip")
                    UniversalPickerFilter.IMAGE_OR_FILE -> true
                }
                if (!visible) return@mapNotNull null

                BrowserFileEntry(
                    file = file,
                    name = name,
                    isDir = isDir,
                    isArchive = isArchive,
                    isImg = isImg,
                    isScript = isScript,
                    sizeLabel = if (isDir) "Folder" else formatEntrySize(file.length())
                )
            }.sortedWith(
                compareByDescending<BrowserFileEntry> { it.isDir }
                    .thenByDescending { it.isArchive || it.isScript }
                    .thenBy { it.name.lowercase(Locale.US) }
            )
            DirectoryScanResult(items, imageCnt, foundScript)
        }
        isScanning = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.86f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }

                if (!hasPermission) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = StatusWarning.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f))
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Allow All-Files Storage Access for zero-copy streaming & ROM folders",
                                style = MaterialTheme.typography.titleSmall,
                                color = StatusWarning
                            )
                            Text(
                                text = "With direct storage permission, Mi Tool Plus reads ROM ZIPs, fastboot scripts, and images directly without copying gigabytes to cache.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Button(
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                    Uri.parse("package:${context.packageName}")
                                                )
                                            )
                                        }.onFailure {
                                            context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                        }
                                    } else {
                                        legacyPermissionLauncher.launch(
                                            arrayOf(
                                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                                            )
                                        )
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = MiOrange),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Grant All-Files Access")
                            }
                        }
                    }
                } else {
                    // Storage volume roots & shortcuts
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        storageRoots.forEach { root: StorageRootOption ->
                            FilterChip(
                                selected = currentDir.absolutePath == root.dir.absolutePath,
                                onClick = { currentDir = root.dir },
                                label = { Text(root.label) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (root.isRemovable) Icons.Rounded.SdCard else Icons.Rounded.PhoneAndroid,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )
                        }
                        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        if (downloads != null && downloads.exists()) {
                            AssistChip(
                                onClick = { currentDir = downloads },
                                label = { Text("Downloads") },
                                leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            )
                        }
                    }

                    // Current path + Up button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(
                            onClick = { currentDir.parentFile?.takeIf { it.canRead() }?.let { currentDir = it } },
                            enabled = currentDir.parentFile?.canRead() == true
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Up")
                        }
                        Text(
                            text = currentDir.absolutePath,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = MiCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // If current folder looks like an unpacked ROM folder (or folder picker enabled)
                    if (onFolderPicked != null && filter == UniversalPickerFilter.ROM_OR_FOLDER) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (scanResult.hasScript || scanResult.imageCount > 0)
                                StatusSuccess.copy(alpha = 0.12f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (scanResult.hasScript)
                                            "Flash script & ${scanResult.imageCount} image(s) detected here"
                                        else if (scanResult.imageCount > 0)
                                            "${scanResult.imageCount} .img files in this folder"
                                        else
                                            "Current folder: ${currentDir.name}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (scanResult.hasScript || scanResult.imageCount > 0) StatusSuccess
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = {
                                    onFolderPicked(currentDir)
                                    onDismiss()
                                }) {
                                    Text("Select Folder")
                                }
                            }
                        }
                    }

                    // File list
                    Box(modifier = Modifier.weight(1f)) {
                        if (isScanning) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        } else if (scanResult.entries.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "No matching files in this folder",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(scanResult.entries, key = { it.file.absolutePath }) { entry ->
                                    val icon = when {
                                        entry.isDir -> Icons.Rounded.Folder
                                        entry.isArchive -> Icons.Rounded.FolderZip
                                        entry.isScript -> Icons.Rounded.Description
                                        entry.isImg -> Icons.Rounded.SdStorage
                                        else -> Icons.AutoMirrored.Rounded.InsertDriveFile
                                    }
                                    val tint = when {
                                        entry.isDir -> MiOrange
                                        entry.isArchive -> StatusSuccess
                                        entry.isScript -> MiCyan
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable {
                                                if (entry.isDir) {
                                                    currentDir = entry.file
                                                } else {
                                                    onFilePicked(entry.file)
                                                    onDismiss()
                                                }
                                            },
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            Icon(icon, contentDescription = null, tint = tint)
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = entry.name,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = entry.sizeLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            if (entry.isDir) {
                                                Icon(
                                                    Icons.Rounded.ChevronRight,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Always-available System SAF fallback footer
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onFallbackSafDocument()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("System Picker", maxLines = 1)
                    }
                    if (onFallbackSafFolder != null) {
                        OutlinedButton(
                            onClick = {
                                onDismiss()
                                onFallbackSafFolder()
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("System Folder", maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PartitionTargetPickerDialog(
    currentTarget: String,
    suggestedTargets: List<String>,
    onDismiss: () -> Unit,
    onSelectTarget: (String) -> Unit
) {
    var query by remember(currentTarget) { mutableStateOf(currentTarget) }
    val quickTargets = remember {
        listOf(
            "boot", "init_boot", "vendor_boot", "recovery", "dtbo",
            "vbmeta", "vbmeta_system", "vbmeta_vendor", "super", "modem", "persist"
        )
    }
    val allTargets = remember(suggestedTargets, quickTargets) {
        (suggestedTargets + quickTargets).distinct()
    }
    val filtered = remember(allTargets, query) {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) allTargets else allTargets.filter { it.lowercase(Locale.US).contains(q) }
    }

    MiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select Target Partition") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Partition name (e.g. boot, init_boot)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(filtered) { target ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onSelectTarget(target)
                                    onDismiss()
                                },
                            shape = RoundedCornerShape(12.dp),
                            color = if (target.equals(currentTarget, ignoreCase = true))
                                MiCyan.copy(alpha = 0.16f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = target,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                if (target.equals(currentTarget, ignoreCase = true)) {
                                    Icon(Icons.Rounded.Check, contentDescription = null, tint = MiCyan, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = query.trim()
                    if (trimmed.isNotEmpty()) {
                        onSelectTarget(trimmed)
                        onDismiss()
                    }
                },
                enabled = query.isNotBlank()
            ) {
                Text("Use Target")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
