package com.maheshtechnicals.mitoolplus.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.core.*
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

private class HubCounts(val fastboot: Int? = null, val recovery: Int? = null, val customRecovery: Int? = null, val root: Int? = null, val modules: Int? = null)

private data class HubCategory(
    val title: String, val subtitle: String, val icon: ImageVector, val color: Color,
    val count: String?, val unit: String, val onClick: () -> Unit
)

/** Landing page of all downloads: ROMs, recoveries and root managers, plus the live download list. */
@Composable
fun DownloadHubScreen(
    onBack: () -> Unit,
    onOpenFastboot: () -> Unit,
    onOpenRecoveryRom: () -> Unit,
    onOpenCustomRecovery: () -> Unit,
    onOpenRoot: () -> Unit,
    onOpenModules: () -> Unit,
    onOpenDownloads: () -> Unit
) {
    val context = LocalContext.current
    val tasks by RomDownloader.tasks.collectAsState()
    var counts by remember { mutableStateOf(HubCounts()) }
    BackHandler(onBack = onBack)

    // Fill the counters (and recognise earlier downloads) in the background; a failing source just shows "—".
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val roms = async { runCatching { RomCatalog.load(context) }.getOrNull() }
            val recs = async { runCatching { RecoveryCatalog.load(context) }.getOrNull() }
            val roots = async { runCatching { RootCatalog.load(context) }.getOrNull() }
            val mods = async { runCatching { ModuleCatalog.load(context) }.getOrNull() }
            val (r, c, m, mo) = listOf(roms, recs, roots, mods).awaitAll()
            @Suppress("UNCHECKED_CAST")
            counts = HubCounts(
                fastboot = (r as? List<MiRom>)?.count { !it.isRecovery }, recovery = (r as? List<MiRom>)?.count { it.isRecovery },
                customRecovery = (c as? List<RecoveryDevice>)?.size, root = (m as? List<RootManager>)?.size,
                modules = (mo as? List<ModuleInfo>)?.size
            )
            runCatching { (mo as? List<ModuleInfo>)?.let { RomDownloader.restore(context, ModuleCatalog.allItems(it)) } }
            runCatching { (r as? List<MiRom>)?.let { RomDownloader.restore(context, it.map { x -> x.toItem() }) } }
            runCatching { (c as? List<RecoveryDevice>)?.let { RomDownloader.restore(context, RecoveryCatalog.allItems(it)) } }
            runCatching { (m as? List<RootManager>)?.let { RomDownloader.restore(context, RootCatalog.allItems(it)) } }
        }
    }

    val active = tasks.filter { it.isActive }
    val categories = listOf(
        HubCategory("Fastboot ROM", "Flash with Mi Flash on an unlocked bootloader", Icons.Rounded.FlashOn, MiOrange, counts.fastboot?.toString(), "ROMs", onOpenFastboot),
        HubCategory("Recovery ROM", "Sideload with Mi Assistant, even when locked", Icons.Rounded.SystemUpdate, MiCyan, counts.recovery?.toString(), "ROMs", onOpenRecoveryRom),
        HubCategory("Custom Recovery", "TWRP, OrangeFox and PitchBlack builds", Icons.Rounded.Build, RecoveryAccent, counts.customRecovery?.toString(), "devices", onOpenCustomRecovery),
        HubCategory("Root Managers", "Magisk, KernelSU, APatch and more", Icons.Rounded.AdminPanelSettings, RootAccent, counts.root?.toString(), "apps", onOpenRoot),
        HubCategory("Modules", "Magisk and KernelSU modules from the Alt Repo", Icons.Rounded.Extension, ModuleAccent, counts.modules?.toString(), "modules", onOpenModules)
    )

    Column(Modifier.fillMaxSize()) {
        HubTopBar("Download Hub", "Everything you need in one place", onBack) {
            IconButton(onClick = onOpenDownloads) {
                BadgedBox(badge = { if (active.isNotEmpty()) Badge { Text("${active.size}") } }) {
                    Icon(Icons.Rounded.Downloading, contentDescription = "My downloads")
                }
            }
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            HeroCard(active, tasks, onOpenDownloads)

            Text("Browse", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 2.dp))
            BoxWithConstraints {
                val columns = if (maxWidth >= 560.dp) 4 else 2
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    categories.chunked(columns).forEach { row ->
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            val full = row.size == 1 && columns == 2 // a lone last card spans the row
                            row.forEach { c -> CategoryCard(c, Modifier.weight(if (full) 2f else 1f).fillMaxHeight()) }
                            if (!full) repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }

            val recent = tasks.takeLast(3).reversed()
            if (recent.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Recent downloads", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = onOpenDownloads) { Text("View all") }
                }
                recent.forEach { RecentRow(it) }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun HeroCard(active: List<DownloadTask>, all: List<DownloadTask>, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        Modifier.fillMaxWidth().clip(shape)
            .background(Brush.linearGradient(listOf(MiOrange.copy(alpha = 0.95f), Color(0xFFB45309), Color(0xFF7C2D12))))
            .clickable(onClick = onOpen).padding(18.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.CloudDownload, null, tint = Color.White, modifier = Modifier.size(26.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        if (active.isEmpty()) "Fast, verified downloads" else "${active.size} download${if (active.size == 1) "" else "s"} running",
                        style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.Bold
                    )
                    Text(
                        if (active.isEmpty()) "${RomDownloader.CONNECTIONS} parallel connections · resume · checksum check"
                        else "${formatSize(active.sumOf { it.speedBps })}/s total",
                        style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.85f)
                    )
                }
                Icon(Icons.Rounded.ChevronRight, null, tint = Color.White)
            }
            if (active.isNotEmpty()) {
                val total = active.sumOf { it.total }.coerceAtLeast(1)
                LinearProgressIndicator(
                    progress = { (active.sumOf { it.downloaded }.toFloat() / total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(), color = Color.White, trackColor = Color.White.copy(alpha = 0.25f)
                )
            } else if (all.isNotEmpty()) {
                Text("${all.count { it.status == DlStatus.DONE }} file${if (all.count { it.status == DlStatus.DONE } == 1) "" else "s"} saved on this phone", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.85f))
            }
        }
    }
}

@Composable
private fun CategoryCard(c: HubCategory, modifier: Modifier) {
    Surface(
        modifier = modifier.clip(RoundedCornerShape(18.dp)).clickable(onClick = c.onClick),
        shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, c.color.copy(alpha = 0.35f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(46.dp).clip(RoundedCornerShape(14.dp)).background(c.color.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(c.icon, null, tint = c.color, modifier = Modifier.size(26.dp))
            }
            Text(c.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(c.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, minLines = 2)
            Spacer(Modifier.height(2.dp))
            Surface(shape = RoundedCornerShape(50), color = c.color.copy(alpha = 0.14f)) {
                Text(
                    if (c.count != null) "${c.count} ${c.unit}" else "— ${c.unit}",
                    color = c.color, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun RecentRow(t: DownloadTask) {
    val color = when (t.status) { DlStatus.DONE -> StatusSuccess; DlStatus.FAILED -> com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger; else -> MiCyan }
    Surface(
        shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(color.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                Icon(kindIcon(t.item.kind), null, tint = color, modifier = Modifier.size(21.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(t.item.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${t.item.kind.label} · ${t.item.version}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                if (t.isActive && t.total > 0) LinearProgressIndicator(progress = { t.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
            Text(
                when (t.status) {
                    DlStatus.DONE -> formatSize(t.total); DlStatus.FAILED -> "Failed"; DlStatus.PAUSED -> "Paused"
                    else -> "${(t.fraction * 100).toInt()}%"
                },
                style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.Bold
            )
        }
    }
}

/** Every download in one list (ROMs, recoveries and apps). */
@Composable
fun AllDownloadsScreen(onBack: () -> Unit, onUseRom: (Uri, String, DlKind) -> Unit) {
    val context = LocalContext.current
    val tasks by RomDownloader.tasks.collectAsState()
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching { RomDownloader.restore(context, RomCatalog.load(context).map { it.toItem() }) }
            runCatching { RomDownloader.restore(context, RecoveryCatalog.allItems(RecoveryCatalog.load(context))) }
            runCatching { RomDownloader.restore(context, RootCatalog.allItems(RootCatalog.load(context))) }
            runCatching { RomDownloader.restore(context, ModuleCatalog.allItems(ModuleCatalog.load(context))) }
        }
    }
    Column(Modifier.fillMaxSize()) {
        HubTopBar("My Downloads", "${tasks.count { it.isActive }} active · ${tasks.count { it.status == DlStatus.DONE }} saved", onBack)
        Box(Modifier.fillMaxSize().padding(horizontal = 12.dp)) { DownloadsPane(tasks, onUseRom) }
    }
}
