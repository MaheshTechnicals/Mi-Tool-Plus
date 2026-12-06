package com.maheshtechnicals.mitoolplus.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.maheshtechnicals.mitoolplus.core.DlStatus
import com.maheshtechnicals.mitoolplus.core.DownloadTask
import com.maheshtechnicals.mitoolplus.core.formatSize
import com.maheshtechnicals.mitoolplus.core.MiRom
import com.maheshtechnicals.mitoolplus.core.RomCatalog
import com.maheshtechnicals.mitoolplus.core.RomDownloader
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess

private sealed interface CatalogState {
    data object Loading : CatalogState
    data class Ready(val roms: List<MiRom>) : CatalogState
    data class Failed(val message: String) : CatalogState
}

/**
 * ROM Download Manager: search the Xiaomi Fastboot ROM feed by device name / codename and download
 * with the built-in multi-connection downloader. Wide screens show both panes side by side,
 * phones use two tabs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RomDownloadScreen(
    initialQuery: String,
    initialMethod: String,
    onBack: () -> Unit,
    onUseRom: (Uri, String, String) -> Unit
) {
    val context = LocalContext.current
    var catalog by remember { mutableStateOf<CatalogState>(CatalogState.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf(initialQuery) }
    var branch by remember { mutableStateOf<String?>(null) }
    var method by remember { mutableStateOf(if (initialMethod.equals("Recovery", true)) "Recovery" else "Fastboot") }
    val tasks by RomDownloader.tasks.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    val isWide = LocalConfiguration.current.screenWidthDp >= 840

    BackHandler(onBack = onBack)

    LaunchedEffect(reload) {
        catalog = CatalogState.Loading
        catalog = try {
            RomCatalog.load(context, forceRefresh = reload > 0).also { roms ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { RomDownloader.restore(context, roms) }
            }.let { CatalogState.Ready(it) }
        }
        catch (e: Exception) { CatalogState.Failed(e.message ?: "Could not load the ROM list") }
    }

    val activeCount = tasks.count { it.isActive }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Column(Modifier.weight(1f)) {
                Text("Download ROM", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Fastboot & Recovery ROMs · ${RomDownloader.CONNECTIONS}-connection downloader",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, contentDescription = "Refresh list") }
        }

        if (isWide) {
            Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.weight(1.3f)) {
                    BrowsePane(catalog, query, { query = it }, branch, { branch = it }, method, { method = it }, tasks) { reload++ }
                }
                Box(Modifier.weight(1f)) { DownloadsPane(tasks, onUseRom) }
            }
        } else {
            TabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.surface) {
                val sel = MaterialTheme.colorScheme.primary
                val unsel = MaterialTheme.colorScheme.onSurfaceVariant
                Tab(selected = tab == 0, onClick = { tab = 0 }, selectedContentColor = sel, unselectedContentColor = unsel, text = { Text("Browse") })
                Tab(
                    selected = tab == 1, onClick = { tab = 1 },
                    selectedContentColor = sel, unselectedContentColor = unsel,
                    text = {
                        BadgedBox(badge = { if (activeCount > 0) Badge { Text("$activeCount") } }) {
                            Text("Downloads", modifier = Modifier.padding(end = if (activeCount > 0) 14.dp else 0.dp))
                        }
                    }
                )
            }
            Box(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                if (tab == 0) BrowsePane(catalog, query, { query = it }, branch, { branch = it }, method, { method = it }, tasks) { reload++ }

                else DownloadsPane(tasks, onUseRom)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowsePane(
    catalog: CatalogState,
    query: String,
    onQuery: (String) -> Unit,
    branch: String?,
    onBranch: (String?) -> Unit,
    method: String,
    onMethod: (String) -> Unit,
    tasks: List<DownloadTask>,
    onRetry: () -> Unit
) {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<MiRom?>(null) }
    pending?.let { rom ->
        ConfirmDownloadDialog(rom, onDismiss = { pending = null }, onConfirm = { RomDownloader.start(context, rom); pending = null })
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = query, onValueChange = onQuery, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            placeholder = { Text("Search device or codename (e.g. lmi, Redmi Note 12)") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Close, contentDescription = "Clear") }
            },
            shape = RoundedCornerShape(14.dp)
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("Fastboot" to Icons.Rounded.FlashOn, "Recovery" to Icons.Rounded.SystemUpdate).forEach { (value, icon) ->
                FilterChip(
                    selected = method == value, onClick = { onMethod(value) }, label = { Text(value) },
                    leadingIcon = { Icon(icon, null, Modifier.size(16.dp)) }
                )
            }
            VerticalDivider(Modifier.height(24.dp).padding(horizontal = 2.dp))
            listOf<Pair<String?, String>>(null to "All", "Stable" to "Stable", "Weekly" to "Weekly").forEach { (value, label) ->
                FilterChip(selected = branch == value, onClick = { onBranch(value) }, label = { Text(label) })
            }
        }
        Text(
            if (method == "Fastboot") "Fastboot ROMs are flashed from the Mi Flash tab (unlocked bootloader)."
            else "Recovery ROMs are installed from the Mi Assistant tab (works with a locked bootloader).",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        when (catalog) {
            CatalogState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator()
                    Text("Loading ROM list…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            is CatalogState.Failed -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Rounded.CloudOff, null, tint = StatusDanger, modifier = Modifier.size(36.dp))
                    Text(catalog.message, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = onRetry) { Text("Retry") }
                }
            }
            is CatalogState.Ready -> {
                val results by produceState(emptyList<MiRom>(), catalog, query, branch, method) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        RomCatalog.search(catalog.roms, query, branch, method)
                    }
                }
                Text(
                    "${results.size} $method ROM${if (results.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (results.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No $method ROM found for this search.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
                        items(results, key = { it.id + it.link }) { rom ->
                            val task = tasks.firstOrNull { it.id == rom.id }
                            RomCard(rom, task) { pending = rom }
                        }
                    }
                }
            }
        }
    }
}

private fun prettyDate(iso: String): String = runCatching {
    java.time.LocalDate.parse(iso).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.US))
}.getOrDefault(iso)

@Composable
private fun InfoChip(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RomCard(rom: MiRom, task: DownloadTask?, onDownload: () -> Unit) {
    val stable = rom.branch.equals("Stable", true)
    val branchColor = if (stable) StatusSuccess else StatusWarning
    Surface(
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(MiCyan.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Rounded.PhoneAndroid, null, tint = MiCyan, modifier = Modifier.size(24.dp)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(rom.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        rom.codename, style = MaterialTheme.typography.bodySmall, color = MiCyan,
                        fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(shape = RoundedCornerShape(50), color = branchColor.copy(alpha = 0.15f)) {
                    Text(
                        rom.branch.uppercase(), color = branchColor,
                        style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
            }

            Text(
                rom.version, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InfoChip(Icons.Rounded.Android, "Android ${rom.android}")
                InfoChip(Icons.Rounded.Storage, formatSize(rom.sizeBytes))
                InfoChip(Icons.Rounded.CalendarMonth, prettyDate(rom.date))
                InfoChip(Icons.Rounded.FolderZip, "${rom.method} .${rom.fileType.ifBlank { "zip" }}")
            }

            when {
                task == null -> Button(
                    onClick = onDownload, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text("Download · ${formatSize(rom.sizeBytes)}")
                }
                task.status == DlStatus.DONE -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = StatusSuccess, modifier = Modifier.size(18.dp))
                    Text("Downloaded & verified", color = StatusSuccess, style = MaterialTheme.typography.labelLarge)
                }
                task.status == DlStatus.FAILED -> OutlinedButton(
                    onClick = onDownload, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Failed · Try again")
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(progress = { task.fraction }, modifier = Modifier.fillMaxWidth())
                    Text(
                        if (task.status == DlStatus.PAUSED) "Paused · ${(task.fraction * 100).toInt()}% — see Downloads"
                        else "Downloading ${(task.fraction * 100).toInt()}% — see Downloads",
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfirmDownloadDialog(rom: MiRom, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val context = LocalContext.current
    val dir = remember { RomDownloader.downloadDir(context) }
    val free = remember { android.os.StatFs(dir.path).availableBytes }
    val enough = free > rom.sizeBytes
    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.CloudDownload, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)) },
        title = { Text("Download this ROM?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(rom.name, style = MaterialTheme.typography.titleSmall)
                @Composable
                fun row(k: String, v: String) = Row {
                    Text(k, Modifier.width(78.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(v, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                }
                row("Type", "${rom.method} ROM")
                row("Codename", rom.codename)
                row("Version", rom.version)
                row("Android", rom.android)
                row("Channel", rom.branch)
                row("Size", formatSize(rom.sizeBytes))
                row("File", rom.fileName)
                row("Save to", if (dir.path.contains("/Android/data/")) "App storage (private folder)" else "Download/MiToolPlus")
                Text(
                    if (enough) "Free space: ${formatSize(free)}. The download uses up to ${RomDownloader.CONNECTIONS} connections, so mobile data usage can be high."
                    else "Not enough free space: ${formatSize(free)} available, ${formatSize(rom.sizeBytes)} needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enough) MaterialTheme.colorScheme.onSurfaceVariant else StatusDanger
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = { Button(onClick = onConfirm, enabled = enough) { Text("Download") } }
    )
}

@Composable
private fun DownloadsPane(tasks: List<DownloadTask>, onUseRom: (Uri, String, String) -> Unit) {
    if (tasks.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.CloudDownload, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
                Text("No downloads yet", style = MaterialTheme.typography.titleSmall)
                Text("Pick a ROM from the Browse tab.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp)) {
        items(tasks.reversed(), key = { it.id }) { DownloadCard(it, onUseRom) }
    }
}

private fun eta(s: Long): String = when {
    s < 0 -> "--"
    s >= 3600 -> "${s / 3600}h ${(s % 3600) / 60}m"
    s >= 60 -> "${s / 60}m ${s % 60}s"
    else -> "${s}s"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadCard(t: DownloadTask, onUseRom: (Uri, String, String) -> Unit) {
    val context = LocalContext.current
    var showProps by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    val (accent, pill, icon) = when (t.status) {
        DlStatus.DONE -> Triple(if (t.verified == false) StatusDanger else StatusSuccess, if (t.verified == false) "CORRUPT?" else "READY", Icons.Rounded.CheckCircle)
        DlStatus.FAILED -> Triple(StatusDanger, "FAILED", Icons.Rounded.ErrorOutline)
        DlStatus.PAUSED -> Triple(StatusWarning, "PAUSED", Icons.Rounded.PauseCircle)
        DlStatus.VERIFYING -> Triple(MiCyan, "VERIFYING", Icons.Rounded.Verified)
        else -> Triple(MiCyan, "DOWNLOADING", Icons.Rounded.CloudDownload)
    }
    val active = t.status == DlStatus.DOWNLOADING || t.status == DlStatus.CONNECTING || t.status == DlStatus.QUEUED

    Surface(
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Header: state icon, device, codename, status pill, menu
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(accent.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) { Icon(icon, null, tint = accent, modifier = Modifier.size(24.dp)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(t.rom.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        t.rom.codename, style = MaterialTheme.typography.bodySmall, color = MiCyan,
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
                t.rom.version, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InfoChip(Icons.Rounded.Android, "Android ${t.rom.android}")
                InfoChip(Icons.Rounded.Storage, formatSize(if (t.total > 0) t.total else t.rom.sizeBytes))
                InfoChip(Icons.Rounded.Tune, t.rom.branch)
                InfoChip(Icons.Rounded.FolderZip, "${t.rom.method} .${t.rom.fileType.ifBlank { "zip" }}")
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
                            InfoChip(Icons.Rounded.AltRoute, "${t.connections} conn")
                        }
                    } else if (t.status == DlStatus.CONNECTING) {
                        Text("Connecting to server…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                DlStatus.VERIFYING -> {
                    Text("${t.verifyPercent}%", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    LinearProgressIndicator(progress = { t.verifyPercent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Checking MD5 so you know the file is not corrupted…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DlStatus.DONE -> Text(
                    when (t.verified) {
                        false -> t.error ?: "MD5 does not match - the file may be corrupted."
                        true -> "MD5 verified · ${formatSize(t.total)} · ready to ${if (t.rom.isRecovery) "install" else "flash"}"
                        null -> "Downloaded · ${formatSize(t.total)} · ready to ${if (t.rom.isRecovery) "install" else "flash"}"
                    },
                    style = MaterialTheme.typography.bodySmall, color = if (t.verified == false) StatusDanger else StatusSuccess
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
                DlStatus.DONE -> Button(
                    onClick = {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", t.file)
                        onUseRom(uri, t.file.name, t.rom.method)
                    },
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(if (t.rom.isRecovery) Icons.Rounded.SystemUpdate else Icons.Rounded.FlashOn, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text(if (t.rom.isRecovery) "Use in Mi Assistant" else "Use for flashing")
                }
                DlStatus.VERIFYING -> Unit
            }
        }
    }

    if (showProps) PropertiesDialog(t) { showProps = false }
    if (confirmDelete) {
        MiAlertDialog(
            onDismissRequest = { confirmDelete = false },
            accent = StatusDanger,
            icon = { Icon(Icons.Rounded.DeleteForever, null, tint = StatusDanger, modifier = Modifier.size(22.dp)) },
            title = { Text("Delete this ROM?") },
            text = { Text("${t.rom.fileName} (${formatSize(t.file.length())}) will be permanently deleted from your storage. You can download it again later.") },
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
private fun DownloadMenu(t: DownloadTask, onProperties: () -> Unit, onDelete: () -> Unit) {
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
            item(Icons.Rounded.Verified, "Verify MD5") { RomDownloader.reverify(t.id) }
            item(Icons.Rounded.Share, "Share file") {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", t.file)
                val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                    .setType("*/*").putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(android.content.Intent.createChooser(send, "Share ROM").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            if (t.rom.md5.isNotBlank()) item(Icons.Rounded.Fingerprint, "Copy MD5") { copy("MD5", t.rom.md5) }
            item(Icons.Rounded.Link, "Copy download link") { copy("Link", t.rom.link) }
            item(Icons.Rounded.VisibilityOff, "Remove from list") { RomDownloader.dismiss(t.id) }
            HorizontalDivider()
            item(Icons.Rounded.DeleteForever, "Delete file", StatusDanger, onDelete)
        }
    }
}

@Composable
private fun PropertiesDialog(t: DownloadTask, onDismiss: () -> Unit) {
    val r = t.rom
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
                row("Device", r.name)
                row("Codename", r.codename, true)
                row("Version", r.version, true)
                row("Android", r.android)
                row("Channel", r.branch)
                row("Released", prettyDate(r.date))
                row("Type", "${r.method} .${r.fileType}")
                row("Size", "${formatSize(t.file.length())} (${"%,d".format(t.file.length())} bytes)")
                row("MD5", r.md5.ifBlank { "n/a" }, true)
                row("File", r.fileName, true)
                row("Location", t.file.parent.orEmpty().substringAfter("/storage/emulated/0/"), true)
                row("Saved", saved)
                row("Status", when (t.verified) { true -> "MD5 verified"; false -> "MD5 mismatch"; null -> "Downloaded" })
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
