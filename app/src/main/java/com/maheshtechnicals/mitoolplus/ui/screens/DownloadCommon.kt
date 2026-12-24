package com.maheshtechnicals.mitoolplus.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.AltRoute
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.maheshtechnicals.mitoolplus.core.*
import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning

// Shared building blocks of the Download Hub: confirm dialog, download cards, menu, properties.

internal fun prettyDate(iso: String): String = runCatching {
    java.time.LocalDate.parse(iso).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.US))
}.getOrDefault(iso)

@Composable
internal fun InfoChip(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(icon, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}

@Composable
internal fun ConfirmDownloadDialog(item: DlItem, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val context = LocalContext.current
    val dir = remember { RomDownloader.downloadDir(context) }
    val free = remember { android.os.StatFs(dir.path).availableBytes }
    // Some catalogs (TWRP) do not list sizes: ask the server once.
    val size by produceState(if (item.sizeBytes > 0) item.sizeBytes else -1L, item) {
        if (item.sizeBytes <= 0) value = RomDownloader.headSize(item)
    }
    // A failed or paused download only needs room for what is still missing.
    val have = remember { RomDownloader.tasks.value.firstOrNull { it.id == item.id }?.downloaded ?: 0L }
    val enough = size <= 0 || free > size - have
    // Android 13+ hides the progress notification until it is allowed: ask now, and download whatever the answer.
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onConfirm() }
    fun download() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        else onConfirm()
    }
    val noun = when (item.kind) { DlKind.ROOT_MANAGER -> "app"; DlKind.MODULE -> "module"; DlKind.CUSTOM_RECOVERY -> "recovery"; else -> "ROM" }
    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.CloudDownload, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)) },
        title = { Text("Download this $noun?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall)
                @Composable
                fun row(k: String, v: String) = Row {
                    Text(k, Modifier.width(78.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(v, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                }
                row("Type", item.kind.label)
                row(if (item.kind == DlKind.ROOT_MANAGER) "Project" else if (item.kind == DlKind.MODULE) "Module ID" else "Codename", item.subtitle)
                row("Version", item.version)
                if (item.android.isNotBlank()) row("Android", item.android)
                row("Channel", item.channel)
                if (item.source.isNotBlank()) row("Source", item.source)
                row("Size", if (size > 0) formatSize(size) else if (size < 0) "Checking…" else "Unknown")
                row("File", item.fileName)
                row("Save to", if (dir.path.contains("/Android/data/")) "App storage (private folder)" else "Download/MiToolPlus")
                Text(
                    if (enough) "Free space: ${formatSize(free)}. The download uses up to ${RomDownloader.CONNECTIONS} connections, so mobile data usage can be high."
                    else "Not enough free space: ${formatSize(free)} available, ${formatSize(size - have)} needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enough) MaterialTheme.colorScheme.onSurfaceVariant else StatusDanger
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = { Button(onClick = ::download, enabled = enough) { Text("Download") } }
    )
}

@Composable
internal fun DownloadsPane(tasks: List<DownloadTask>, onUseRom: (Uri, String, DlKind) -> Unit) {
    if (tasks.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.CloudDownload, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
                Text("No downloads yet", style = MaterialTheme.typography.titleSmall)
                Text("Pick a file from the Browse tab.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    val context = LocalContext.current
    var selected by remember { mutableStateOf(setOf<String>()) }
    var selecting by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    // Forget ids of entries that no longer exist (deleted or removed).
    val ids = tasks.map { it.id }.toSet()
    LaunchedEffect(ids) { selected = selected.filter { it in ids }.toSet() }
    androidx.activity.compose.BackHandler(enabled = selecting) { selecting = false; selected = emptySet() }

    if (confirm) {
        val victims = tasks.filter { it.id in selected }
        MiAlertDialog(
            onDismissRequest = { confirm = false },
            accent = StatusDanger,
            icon = { Icon(Icons.Rounded.DeleteForever, null, tint = StatusDanger, modifier = Modifier.size(22.dp)) },
            title = { Text("Delete ${victims.size} file${if (victims.size == 1) "" else "s"}?") },
            text = { Text("They will be permanently deleted from your storage (${formatSize(victims.sumOf { if (it.file.exists()) it.file.length() else 0L })}). Running downloads are cancelled. You can download them again later.") },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
            confirmButton = {
                Button(
                    onClick = {
                        victims.forEach { RomDownloader.deleteFile(context, it.id) }
                        confirm = false; selecting = false; selected = emptySet()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger, contentColor = androidx.compose.ui.graphics.Color.White)
                ) { Text("Delete") }
            }
        )
    }

    Column(Modifier.fillMaxSize()) {
        if (selecting) {
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), modifier = Modifier.padding(top = 4.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { selecting = false; selected = emptySet() }) { Icon(Icons.Rounded.Close, "Cancel selection") }
                    Text("${selected.size} selected", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    IconButton(onClick = { selected = if (selected.size == tasks.size) emptySet() else ids }) {
                        Icon(Icons.Rounded.SelectAll, "Select all")
                    }
                    IconButton(onClick = { selected.forEach { RomDownloader.dismiss(context, it) }; selecting = false; selected = emptySet() }, enabled = selected.isNotEmpty()) {
                        Icon(Icons.Rounded.VisibilityOff, "Remove from list")
                    }
                    IconButton(onClick = { confirm = true }, enabled = selected.isNotEmpty()) {
                        Icon(Icons.Rounded.DeleteForever, "Delete selected", tint = if (selected.isNotEmpty()) StatusDanger else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${tasks.size} item${if (tasks.size == 1) "" else "s"} · long-press to select", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                TextButton(onClick = { selecting = true }) {
                    Icon(Icons.Rounded.Checklist, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Select")
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp)) {
            items(tasks.reversed(), key = { it.id }) { t ->
                DownloadCard(
                    t, onUseRom, selectionMode = selecting, selected = t.id in selected,
                    onToggle = { selected = if (t.id in selected) selected - t.id else selected + t.id },
                    onLongSelect = { if (!selecting) { selecting = true; selected = selected + t.id } }
                )
            }
        }
    }
}

internal fun eta(s: Long): String = when {
    s < 0 -> "--"
    s >= 3600 -> "${s / 3600}h ${(s % 3600) / 60}m"
    s >= 60 -> "${s / 60}m ${s % 60}s"
    else -> "${s}s"
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun DownloadCard(
    t: DownloadTask, onUseRom: (Uri, String, DlKind) -> Unit,
    selectionMode: Boolean = false, selected: Boolean = false, onToggle: () -> Unit = {}, onLongSelect: () -> Unit = {}
) {
    val context = LocalContext.current
    var showProps by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    val (accent, pill, icon) = when (t.status) {
        DlStatus.DONE -> Triple(if (t.usable) StatusSuccess else StatusDanger, if (t.usable) "READY" else if (t.verified == false) "CHECK FAILED" else "NOT VERIFIED", if (t.usable) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline)
        DlStatus.FAILED -> Triple(StatusDanger, "FAILED", Icons.Rounded.ErrorOutline)
        DlStatus.PAUSED -> Triple(StatusWarning, "PAUSED", Icons.Rounded.PauseCircle)
        DlStatus.VERIFYING -> Triple(MiCyan, "VERIFYING", Icons.Rounded.Verified)
        else -> Triple(MiCyan, "DOWNLOADING", Icons.Rounded.CloudDownload)
    }
    val active = t.status == DlStatus.DOWNLOADING || t.status == DlStatus.CONNECTING || t.status == DlStatus.QUEUED

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else accent.copy(alpha = 0.45f)),
        modifier = Modifier.clip(RoundedCornerShape(16.dp)).combinedClickable(onClick = { if (selectionMode) onToggle() }, onLongClick = onLongSelect)
    ) {
      Box {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Header: state icon, device, codename, status pill, menu
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (selectionMode) Checkbox(checked = selected, onCheckedChange = { onToggle() }, modifier = Modifier.size(42.dp))
                Box(
                    Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(accent.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) { Icon(icon, null, tint = accent, modifier = Modifier.size(24.dp)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(t.item.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        t.item.subtitle, style = MaterialTheme.typography.bodySmall, color = MiCyan,
                        fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(shape = RoundedCornerShape(50), color = accent.copy(alpha = 0.15f)) {
                    Text(
                        pill, color = accent, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
                if (t.status == DlStatus.DONE) {
                    DownloadMenu(t, onProperties = { showProps = true }, onDelete = { confirmDelete = true })
                }
            }

            Text(
                t.item.version, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (t.item.android.isNotBlank()) InfoChip(Icons.Rounded.Android, "Android ${t.item.android}")
                InfoChip(Icons.Rounded.Storage, formatSize(if (t.total > 0) t.total else t.item.sizeBytes))
                InfoChip(Icons.Rounded.Tune, t.item.channel)
                InfoChip(kindIcon(t.item.kind), "${t.item.kind.label} .${t.item.fileType.ifBlank { "zip" }}")
            }

            // State body
            when (t.status) {
                DlStatus.DOWNLOADING, DlStatus.PAUSED, DlStatus.QUEUED, DlStatus.CONNECTING -> {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            if (t.status == DlStatus.CONNECTING || t.total <= 0) "…" else "${(t.fraction * 100).toInt()}%",
                            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            "${formatSize(t.downloaded)} / ${formatSize(t.total)}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (t.status == DlStatus.CONNECTING || t.total <= 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(
                        progress = { t.fraction }, modifier = Modifier.fillMaxWidth(),
                        color = if (t.status == DlStatus.PAUSED) StatusWarning else MaterialTheme.colorScheme.primary
                    )
                    if (t.status == DlStatus.DOWNLOADING) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            InfoChip(Icons.Rounded.Speed, "${formatSize(t.speedBps)}/s")
                            InfoChip(Icons.Rounded.Timer, "ETA ${eta(t.etaSeconds)}")
                            InfoChip(Icons.AutoMirrored.Rounded.AltRoute, "${t.connections} conn")
                        }
                    } else if (t.status == DlStatus.CONNECTING) {
                        Text("Connecting to server…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                DlStatus.VERIFYING -> {
                    Text("${t.verifyPercent}%", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    LinearProgressIndicator(progress = { t.verifyPercent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Checking ${checksumName(t.item)} so you know the file is not corrupted…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DlStatus.DONE -> Text(
                    when (t.verified) {
                        false -> t.error ?: "${checksumName(t.item)} does not match - the file may be corrupted."
                        true -> "${checksumName(t.item)} verified · ${formatSize(t.total)} · ${readyHint(t.item)}"
                        null -> if (RomDownloader.hasChecksum(t.item)) "${checksumName(t.item)} not checked yet - verify before using this file."
                                else "Downloaded · ${formatSize(t.total)} · no checksum published · ${readyHint(t.item)}"
                    },
                    style = MaterialTheme.typography.bodySmall, color = if (t.usable) StatusSuccess else StatusDanger
                )
                DlStatus.FAILED -> Text(
                    t.error ?: "Download failed", style = MaterialTheme.typography.bodySmall, color = StatusDanger
                )
            }

            // Actions
            when (t.status) {
                DlStatus.DOWNLOADING, DlStatus.CONNECTING, DlStatus.QUEUED -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { RomDownloader.pause(t.id) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                        Icon(Icons.Rounded.Pause, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Pause")
                    }
                    OutlinedButton(
                        onClick = { RomDownloader.cancel(context, t.id) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, StatusDanger.copy(alpha = 0.6f))
                    ) {
                        Icon(Icons.Rounded.Close, null, Modifier.size(16.dp), tint = StatusDanger); Spacer(Modifier.width(6.dp))
                        Text("Cancel", color = StatusDanger)
                    }
                }
                DlStatus.PAUSED, DlStatus.FAILED -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { RomDownloader.resume(context, t.id) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                        Icon(if (t.status == DlStatus.FAILED) Icons.Rounded.Refresh else Icons.Rounded.PlayArrow, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp)); Text(if (t.status == DlStatus.FAILED) "Retry" else "Resume")
                    }
                    OutlinedButton(
                        onClick = { RomDownloader.cancel(context, t.id) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, StatusDanger.copy(alpha = 0.6f))
                    ) {
                        Icon(Icons.Rounded.Close, null, Modifier.size(16.dp), tint = StatusDanger); Spacer(Modifier.width(6.dp))
                        Text("Cancel", color = StatusDanger)
                    }
                }
                DlStatus.DONE -> when {
                    !t.usable -> OutlinedButton(
                        onClick = { if (t.needsVerification) RomDownloader.reverify(t.id) },
                        enabled = t.needsVerification,
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Verified, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                        Text(if (t.needsVerification) "Verify ${checksumName(t.item)}" else "Do not use - delete and download again")
                    }
                    t.item.isApk -> Button(
                        onClick = { installApk(context, t.file) },
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.InstallMobile, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Install")
                    }
                    t.item.isRom -> Button(
                        onClick = {
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", t.file)
                            onUseRom(uri, t.file.name, t.item.kind)
                        },
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(if (t.item.kind == DlKind.RECOVERY_ROM) Icons.Rounded.SystemUpdate else Icons.Rounded.FlashOn, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                        Text(if (t.item.kind == DlKind.RECOVERY_ROM) "Use in Mi Assistant" else "Use for flashing")
                    }
                    else -> OutlinedButton(
                        onClick = { shareFile(context, t.file) },
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Share file")
                    }
                }
                DlStatus.VERIFYING -> Unit
            }
        }
        if (selectionMode) Box(Modifier.matchParentSize().clickable(onClick = onToggle))
      }
    }

    if (showProps) PropertiesDialog(t) { showProps = false }
    if (confirmDelete) {
        MiAlertDialog(
            onDismissRequest = { confirmDelete = false },
            accent = StatusDanger,
            icon = { Icon(Icons.Rounded.DeleteForever, null, tint = StatusDanger, modifier = Modifier.size(22.dp)) },
            title = { Text("Delete this file?") },
            text = { Text("${t.item.fileName} (${formatSize(t.file.length())}) will be permanently deleted from your storage. You can download it again later.") },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
            confirmButton = {
                Button(
                    onClick = { confirmDelete = false; RomDownloader.deleteFile(context, t.id) },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger, contentColor = androidx.compose.ui.graphics.Color.White)
                ) { Text("Delete") }
            }
        )
    }
}

@Composable
internal fun DownloadMenu(t: DownloadTask, onProperties: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    fun copy(label: String, value: String) {
        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
        android.widget.Toast.makeText(context, "$label copied", android.widget.Toast.LENGTH_SHORT).show()
    }
    @Composable
    fun item(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified, action: () -> Unit) {
        DropdownMenuItem(
            text = { Text(text, color = color) },
            leadingIcon = { Icon(icon, null, tint = if (color == androidx.compose.ui.graphics.Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else color) },
            onClick = { open = false; action() }
        )
    }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Rounded.MoreVert, contentDescription = "More options")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            item(Icons.Rounded.Info, "Properties", action = onProperties)
            if (RomDownloader.hasChecksum(t.item)) item(Icons.Rounded.Verified, "Verify ${checksumName(t.item)}") { RomDownloader.reverify(t.id) }
            item(Icons.Rounded.Share, "Share file") { shareFile(context, t.file) }
            if (t.item.md5.isNotBlank()) item(Icons.Rounded.Fingerprint, "Copy MD5") { copy("MD5", t.item.md5) }
            if (t.item.sha256.isNotBlank()) item(Icons.Rounded.Fingerprint, "Copy SHA-256") { copy("SHA-256", t.item.sha256) }
            item(Icons.Rounded.Link, "Copy download link") { copy("Link", t.item.link) }
            item(Icons.Rounded.VisibilityOff, "Remove from list") { RomDownloader.dismiss(context, t.id) }
            HorizontalDivider()
            item(Icons.Rounded.DeleteForever, "Delete file", StatusDanger, onDelete)
        }
    }
}

@Composable
internal fun PropertiesDialog(t: DownloadTask, onDismiss: () -> Unit) {
    val r = t.item
    val saved = remember(t.file) {
        java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(t.file.lastModified()))
    }
    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Info, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)) },
        title = { Text("Properties") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                @Composable
                fun row(k: String, v: String, mono: Boolean = false) = Row {
                    Text(k, Modifier.width(84.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        v, Modifier.weight(1f), fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium,
                        fontFamily = if (mono) FontFamily.Monospace else null
                    )
                }
                row(if (r.kind == DlKind.ROOT_MANAGER) "App" else if (r.kind == DlKind.MODULE) "Module" else "Device", r.title)
                row(if (r.kind == DlKind.ROOT_MANAGER) "Project" else if (r.kind == DlKind.MODULE) "Module ID" else "Codename", r.subtitle, true)
                row("Version", r.version, true)
                if (r.android.isNotBlank()) row("Android", r.android)
                row("Channel", r.channel)
                if (r.source.isNotBlank()) row("Source", r.source)
                if (r.date.isNotBlank()) row("Released", prettyDate(r.date))
                row("Type", "${r.kind.label} .${r.fileType}")
                row("Size", "${formatSize(t.file.length())} (${"%,d".format(t.file.length())} bytes)")
                if (r.sha256.isNotBlank()) row("SHA-256", r.sha256, true)
                row("MD5", r.md5.ifBlank { "n/a" }, true)
                row("File", r.fileName, true)
                row("Location", t.file.parent.orEmpty().substringAfter("/storage/emulated/0/"), true)
                row("Saved", saved)
                row("Status", when (t.verified) { true -> "${checksumName(t.item)} verified"; false -> "${checksumName(t.item)} mismatch"; null -> if (RomDownloader.hasChecksum(t.item)) "Not verified yet" else "Downloaded (no checksum published)" })
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

internal fun checksumName(item: DlItem) = if (item.sha256.length == 64) "SHA-256" else "MD5"

internal fun readyHint(item: DlItem) = when {
    item.isApk -> "ready to install"
    item.kind == DlKind.MODULE -> "install from Magisk / KernelSU > Modules"
    item.kind == DlKind.FASTBOOT -> "ready to flash"
    item.kind == DlKind.RECOVERY_ROM -> "ready to install"
    item.fileType == "img" || item.fileType == "tar" -> "flash with: fastboot flash recovery ${item.fileName}"
    else -> "flash from your current recovery"
}

internal fun kindIcon(kind: DlKind) = when (kind) {
    DlKind.FASTBOOT -> Icons.Rounded.FlashOn
    DlKind.RECOVERY_ROM -> Icons.Rounded.SystemUpdate
    DlKind.CUSTOM_RECOVERY -> Icons.Rounded.Build
    DlKind.ROOT_MANAGER -> Icons.Rounded.AdminPanelSettings
    DlKind.MODULE -> Icons.Rounded.Extension
}

internal fun shareFile(context: android.content.Context, file: java.io.File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val send = android.content.Intent(android.content.Intent.ACTION_SEND)
        .setType("*/*").putExtra(android.content.Intent.EXTRA_STREAM, uri)
        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(android.content.Intent.createChooser(send, "Share file").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Opens the system package installer for a downloaded APK, asking for the "install unknown apps" permission first. */
internal fun installApk(context: android.content.Context, file: java.io.File) {
    if (!AppUpdater.canInstall(context)) {
        android.widget.Toast.makeText(context, "Allow Mi Tool Plus to install apps, then tap Install again", android.widget.Toast.LENGTH_LONG).show()
        AppUpdater.openInstallPermissionSettings(context)
        return
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    context.startActivity(
        android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

/** Screen header used by every Download Hub page. */
@Composable
internal fun HubTopBar(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    onRefresh: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
        if (onRefresh != null) IconButton(onClick = onRefresh) { Icon(Icons.Rounded.Refresh, contentDescription = "Refresh list") }
    }
}

/**
 * Browse / Downloads layout shared by the recovery and root-manager pages: two tabs on phones,
 * two panes side by side on wide screens. [kinds] limits the Downloads list to this page's files.
 */
@Composable
internal fun BrowseDownloadsLayout(
    kinds: Set<DlKind>,
    onUseRom: (Uri, String, DlKind) -> Unit,
    browse: @Composable () -> Unit
) {
    val all by RomDownloader.tasks.collectAsState()
    val tasks = remember(all) { all.filter { it.item.kind in kinds } }
    val activeCount = tasks.count { it.isActive }
    var tab by remember { mutableIntStateOf(0) }
    if (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 840) {
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1.3f)) { browse() }
            Box(Modifier.weight(1f)) { DownloadsPane(tasks, onUseRom) }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            PrimaryTabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.surface) {
                val sel = MaterialTheme.colorScheme.primary
                val unsel = MaterialTheme.colorScheme.onSurfaceVariant
                Tab(selected = tab == 0, onClick = { tab = 0 }, selectedContentColor = sel, unselectedContentColor = unsel, text = { Text("Browse") })
                Tab(
                    selected = tab == 1, onClick = { tab = 1 }, selectedContentColor = sel, unselectedContentColor = unsel,
                    text = {
                        BadgedBox(badge = { if (activeCount > 0) Badge { Text("$activeCount") } }) {
                            Text("Downloads", modifier = Modifier.padding(end = if (activeCount > 0) 14.dp else 0.dp))
                        }
                    }
                )
            }
            Box(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                if (tab == 0) browse() else DownloadsPane(tasks, onUseRom)
            }
        }
    }
}

@Composable
internal fun LoadingBox(text: String) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator()
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ErrorBox(message: String, onRetry: () -> Unit) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Rounded.CloudOff, null, tint = StatusDanger, modifier = Modifier.size(36.dp))
        Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = onRetry) { Text("Retry") }
    }
}

/** Compact status + action strip for a file that already has a download task. */
@Composable
internal fun TaskStrip(task: DownloadTask) {
    val context = LocalContext.current
    when {
        task.status == DlStatus.DONE -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.CheckCircle, null, tint = StatusSuccess, modifier = Modifier.size(18.dp))
            Text(
                if (task.verified == false) "Downloaded · checksum mismatch" else if (task.verified == true) "Downloaded & verified" else if (task.needsVerification) "Downloaded · not verified yet" else "Downloaded · no checksum published",
                color = if (task.usable) StatusSuccess else StatusDanger,
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f)
            )
            if (task.item.isApk && !task.usable) OutlinedButton(onClick = { if (task.needsVerification) RomDownloader.reverify(task.id) }, enabled = task.needsVerification, shape = RoundedCornerShape(12.dp)) {
                Text("Verify")
            } else if (task.item.isApk) Button(onClick = { installApk(context, task.file) }, shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Rounded.InstallMobile, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Install")
            } else OutlinedButton(onClick = { shareFile(context, task.file) }, shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Rounded.Share, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Share")
            }
        }
        // Continues the partial file directly: no dialog asking for room for the whole file again.
        task.status == DlStatus.FAILED -> OutlinedButton(onClick = { RomDownloader.start(context, task.item) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
            Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Failed · Try again")
        }
        else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (task.status == DlStatus.CONNECTING || task.total <= 0) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { if (task.status == DlStatus.VERIFYING) task.verifyPercent / 100f else task.fraction }, modifier = Modifier.fillMaxWidth())
            Text(
                when (task.status) {
                    DlStatus.PAUSED -> "Paused · ${(task.fraction * 100).toInt()}% — see Downloads"
                    DlStatus.VERIFYING -> "Verifying ${checksumName(task.item)}… ${task.verifyPercent}%"
                    DlStatus.DOWNLOADING -> "Downloading ${(task.fraction * 100).toInt()}% · ${formatSize(task.speedBps)}/s — see Downloads"
                    else -> "Connecting…"
                },
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** One place for catalog links: HTTPS only, never throws, tells the user when nothing can open it. */
internal fun openLink(context: android.content.Context, url: String?) {
    val u = url?.trim().orEmpty()
    val uri = runCatching { android.net.Uri.parse(u) }.getOrNull()
    if (uri == null || !u.startsWith("https://", true) || uri.host.isNullOrBlank()) {
        android.widget.Toast.makeText(context, "This link is not available", android.widget.Toast.LENGTH_SHORT).show(); return
    }
    try {
        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        android.widget.Toast.makeText(context, "No app can open this link", android.widget.Toast.LENGTH_SHORT).show()
    }
}
