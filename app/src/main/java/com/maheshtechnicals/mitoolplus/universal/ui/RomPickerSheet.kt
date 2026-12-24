package com.maheshtechnicals.mitoolplus.universal.ui

import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.sp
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
import com.maheshtechnicals.mitoolplus.universal.script.RomArchiveExtractor
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class UniversalPickerFilter {
    ROM_OR_FOLDER,
    ZIP_ARCHIVE,
    /** A ROM ZIP or a bare payload.bin, for the partition extractor (G-30). */
    ZIP_OR_PAYLOAD,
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
    var pendingPick by remember { mutableStateOf<File?>(null) }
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
                val isArchive = !isDir && RomArchiveExtractor.isArchiveName(lower)
                val isImg = !isDir && (lower.endsWith(".img") || lower.endsWith(".bin") || lower.endsWith(".mbn") || lower.endsWith(".elf"))
                val isScript = !isDir && (lower.endsWith(".bat") || lower.endsWith(".sh") || lower == "flash_info.txt" || lower == "android-info.txt")

                if (isImg) imageCnt++
                if (isScript) foundScript = true

                val visible = when (filter) {
                    UniversalPickerFilter.ROM_OR_FOLDER -> isDir || isArchive || isImg || isScript
                    UniversalPickerFilter.ZIP_ARCHIVE -> isDir || lower.endsWith(".zip")
                    UniversalPickerFilter.ZIP_OR_PAYLOAD -> isDir || lower.endsWith(".zip") || lower == "payload.bin"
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

    // Back goes up one folder while there is a readable parent; the close button always closes (audit E24).
    val upFolder = currentDir.parentFile?.takeIf { it.canRead() }
    Dialog(
        onDismissRequest = { if (upFolder != null) currentDir = upFolder else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                // In landscape / split screen use the whole height, or the footer buttons are cut off (audit E10).
                .fillMaxHeight(if (isCrampedWindow()) 1f else 0.86f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            val cramped = isCrampedWindow()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (cramped) Modifier.verticalScroll(rememberScrollState()) else Modifier)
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
                                            // Some OEM / TV / work-profile builds have neither screen: fall back to the system
                                            // pickers instead of crashing (audit E11).
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                            }.onFailure {
                                                onDismiss()
                                                onFallbackSafDocument()
                                            }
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
                    Box(modifier = if (cramped) Modifier.height(220.dp) else Modifier.weight(1f)) {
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
                                                    pendingPick = entry.file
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
                                                    Icons.AutoMirrored.Rounded.KeyboardArrowRight,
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

                pendingPick?.let { file ->
                    AlertDialog(
                        onDismissRequest = { pendingPick = null },
                        title = { Text("Use this file?") },
                        text = { Text("${file.name}\n${formatEntrySize(file.length())}") },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingPick = null
                                onFilePicked(file)
                                onDismiss()
                            }) { Text("Use file") }
                        },
                        dismissButton = { TextButton(onClick = { pendingPick = null }) { Text("Cancel") } }
                    )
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

private data class TargetInfo(val name: String, val caption: String, val icon: ImageVector)

/** The partitions flashed most often, in the order people reach for them. Shown first, as large tiles. */
private val popularTargets = listOf(
    TargetInfo("boot", "Kernel & root", Icons.Rounded.Memory),
    TargetInfo("init_boot", "GKI ramdisk", Icons.Rounded.Layers),
    TargetInfo("vendor_boot", "Vendor ramdisk", Icons.Rounded.DeveloperBoard),
    TargetInfo("recovery", "Recovery", Icons.Rounded.SettingsBackupRestore),
    TargetInfo("vbmeta", "Verified boot", Icons.Rounded.VerifiedUser),
    TargetInfo("dtbo", "Device tree", Icons.Rounded.AccountTree),
    TargetInfo("super", "System, vendor…", Icons.Rounded.Storage),
    TargetInfo("vbmeta_system", "VBMeta system", Icons.Rounded.Shield),
    TargetInfo("modem", "Radio / baseband", Icons.Rounded.CellTower)
)

/** Icon and short description of any partition, so every entry of the picker reads like the popular ones. */
private fun partitionTile(name: String): TargetInfo {
    val (caption, icon) = when (val key = name.lowercase(Locale.US)) {
        "system" -> "Android system" to Icons.Rounded.Android
        "system_ext" -> "System extras" to Icons.Rounded.Extension
        "product" -> "Product apps" to Icons.Rounded.Apps
        "vendor" -> "Vendor files" to Icons.Rounded.Business
        "odm" -> "ODM files" to Icons.Rounded.Factory
        "super_empty" -> "Super layout" to Icons.Rounded.Storage
        "userdata" -> "Erases your data" to Icons.Rounded.DeleteForever
        "metadata" -> "Encryption data" to Icons.Rounded.Key
        "cache" -> "Cache" to Icons.Rounded.Cached
        "persist" -> "Calibration" to Icons.Rounded.Save
        "cust" -> "Region extras" to Icons.Rounded.Tune
        "logo", "splash" -> "Boot logo" to Icons.Rounded.Image
        "preloader" -> "First boot stage" to Icons.Rounded.PowerSettingsNew
        "lk", "xbl", "xbl_config", "abl", "aboot", "sbl1", "uefi", "bootloader" -> "Bootloader" to Icons.Rounded.RocketLaunch
        "tee", "tz" -> "Trusted OS" to Icons.Rounded.Security
        "keymaster", "km4" -> "Keystore" to Icons.Rounded.Key
        "gz", "hyp" -> "Hypervisor" to Icons.Rounded.ViewInAr
        "scp" -> "Sensor chip" to Icons.Rounded.Sensors
        "sspm" -> "Power control" to Icons.Rounded.BatteryChargingFull
        "spmfw" -> "Sleep control" to Icons.Rounded.Bedtime
        "mcupm" -> "CPU power" to Icons.Rounded.Bolt
        "dpm" -> "RAM power" to Icons.Rounded.Memory
        "mcf_ota" -> "Modem config" to Icons.Rounded.Tune
        "apusys" -> "AI processor" to Icons.Rounded.Psychology
        "ccu" -> "Camera control" to Icons.Rounded.PhotoCamera
        "gpueb" -> "GPU control" to Icons.Rounded.VideogameAsset
        "vcp" -> "Video chip" to Icons.Rounded.Movie
        "pi_img" -> "Platform init" to Icons.Rounded.Build
        "dsp", "audio_dsp" -> "Audio DSP" to Icons.Rounded.GraphicEq
        "connsys_bt", "bluetooth" -> "Bluetooth" to Icons.Rounded.Bluetooth
        "connsys_wifi" -> "Wi-Fi" to Icons.Rounded.Wifi
        "connsys_gnss" -> "GPS" to Icons.Rounded.GpsFixed
        "devcfg" -> "Device config" to Icons.Rounded.SettingsInputComponent
        else -> when {
            key.endsWith("_dlkm") -> "Kernel modules" to Icons.Rounded.SettingsInputComponent
            key.startsWith("vbmeta") -> "Verified boot" to Icons.Rounded.Shield
            key.startsWith("modem") || key.startsWith("fsg") -> "Radio data" to Icons.Rounded.CellTower
            else -> "Firmware" to Icons.Rounded.SdCard
        }
    }
    return TargetInfo(name, caption, icon)
}

@Composable
private fun PickerSectionHeader(text: String, icon: ImageVector, tint: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text.uppercase(Locale.US),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = tint,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
private fun TargetTile(item: TargetInfo, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        modifier = Modifier.fillMaxWidth().clip(shape).selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = shape,
        color = if (selected) MiCyan.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MiCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier.size(34.dp).clip(CircleShape)
                    .background(if (selected) MiCyan.copy(alpha = 0.25f) else MiOrange.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (selected) Icons.Rounded.Check else item.icon,
                    contentDescription = null,
                    tint = if (selected) MiCyan else MiOrange,
                    modifier = Modifier.size(19.dp)
                )
            }
            Text(
                text = item.name,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = item.caption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun PartitionTargetPickerDialog(
    currentTarget: String,
    suggestedTargets: List<String>,
    title: String = "Choose Target Partition",
    dismissOnSelect: Boolean = true,
    onDismiss: () -> Unit,
    onSelectTarget: (String) -> Unit
) {
    var query by remember(currentTarget) { mutableStateOf("") }
    val q = query.trim().lowercase(Locale.US)
    val popularNames = remember { popularTargets.map { it.name } }
    val others = remember(suggestedTargets) { suggestedTargets.filter { it !in popularNames }.distinct() }
    val searchResults = remember(q, others) {
        if (q.isEmpty()) emptyList() else (popularNames + others).filter { it.lowercase(Locale.US).contains(q) }
    }
    val customName = query.trim()
    val customValid = customName.matches(Regex("[A-Za-z0-9_]+"))
    fun pick(target: String) {
        onSelectTarget(target)
        if (dismissOnSelect) onDismiss()
    }

    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Memory, contentDescription = null, tint = MiOrange) },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (currentTarget.isNotBlank()) {
                    Text(
                        text = "Current: $currentTarget",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MiCyan
                    )
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search or type a name") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, contentDescription = "Clear") }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (q.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            PickerSectionHeader("Popular", Icons.Rounded.Star, MiOrange)
                        }
                        gridItems(popularTargets) { tile ->
                            TargetTile(tile, tile.name.equals(currentTarget, ignoreCase = true)) { pick(tile.name) }
                        }
                        if (others.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                PickerSectionHeader("All partitions", Icons.Rounded.GridView, MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            gridItems(others) { name ->
                                TargetTile(partitionTile(name), name.equals(currentTarget, ignoreCase = true)) { pick(name) }
                            }
                        }
                    } else {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            PickerSectionHeader("${searchResults.size} match${if (searchResults.size == 1) "" else "es"}", Icons.Rounded.Search, MiCyan)
                        }
                        gridItems(searchResults) { name ->
                            val tile = popularTargets.firstOrNull { it.name == name } ?: partitionTile(name)
                            TargetTile(tile, name.equals(currentTarget, ignoreCase = true)) { pick(name) }
                        }
                        if (searchResults.isEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Text(
                                    text = if (customValid) "No partition named \"$customName\". You can still use it as a custom target."
                                    else "Use letters, numbers and underscores only.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { if (customValid) pick(customName) },
                enabled = customValid,
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(if (customValid) "Use \"$customName\"" else "Use custom name")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
