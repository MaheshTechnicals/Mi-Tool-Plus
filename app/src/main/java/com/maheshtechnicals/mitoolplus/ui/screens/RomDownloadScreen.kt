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
import com.maheshtechnicals.mitoolplus.core.DlKind
import com.maheshtechnicals.mitoolplus.core.toItem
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
    onUseRom: (Uri, String, DlKind) -> Unit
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
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { RomDownloader.restore(context, roms.map { it.toItem() }) }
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
            PrimaryTabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.surface) {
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
        ConfirmDownloadDialog(rom.toItem(), onDismiss = { pending = null }, onConfirm = { RomDownloader.start(context, rom.toItem()); pending = null })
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
                            RomCard(rom, task) {
                                // "Try again" continues the partial file: no dialog asking for room for all of it again.
                                if (task?.status == DlStatus.FAILED) RomDownloader.start(context, rom.toItem()) else pending = rom
                            }
                        }
                    }
                }
            }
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
                    Text(if (task.verified == true) "Downloaded & verified" else if (task.usable) "Downloaded" else "Downloaded · not verified", color = if (task.usable) StatusSuccess else StatusDanger, style = MaterialTheme.typography.labelLarge)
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

