package com.maheshtechnicals.mitoolplus.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.core.*
import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val RootAccent = Color(0xFF34D399)

private fun managerColor(key: String) = when (key) {
    "magisk" -> Color(0xFF00AF9C)
    "kernelsu", "kernelsu-next" -> Color(0xFF60A5FA)
    "apatch" -> Color(0xFFFB7185)
    "sukisu-ultra", "resukisu" -> Color(0xFFFBBF24)
    else -> MiCyan
}

private sealed interface RootState {
    data object Loading : RootState
    data class Ready(val managers: List<RootManager>) : RootState
    data class Failed(val message: String) : RootState
}

private fun compact(n: Long) = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1e6)
    n >= 1_000 -> "%.1fK".format(n / 1e3)
    else -> "$n"
}

/** Root Managers (Magisk, KernelSU family, APatch ...) from the Mi Tool Plus root_managers API. */
@Composable
fun RootManagerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf<RootState>(RootState.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    BackHandler(onBack = onBack)

    LaunchedEffect(reload) {
        state = RootState.Loading
        state = try {
            val m = RootCatalog.load(context, forceRefresh = reload > 0)
            withContext(Dispatchers.IO) { RomDownloader.restore(context, RootCatalog.allItems(m)) }
            RootState.Ready(m)
        } catch (e: Exception) { RootState.Failed(e.message ?: "Could not load the root manager list") }
    }

    Column(Modifier.fillMaxSize()) {
        HubTopBar("Root Managers", "Magisk · KernelSU · APatch — latest releases", onBack, { reload++ })
        BrowseDownloadsLayout(setOf(DlKind.ROOT_MANAGER), { _, _, _ -> }) {
            when (val s = state) {
                RootState.Loading -> LoadingBox("Loading root managers…")
                is RootState.Failed -> ErrorBox(s.message) { reload++ }
                is RootState.Ready -> RootList(s.managers)
            }
        }
    }
}

@Composable
private fun RootList(managers: List<RootManager>) {
    val tasks by RomDownloader.tasks.collectAsState()
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(top = 6.dp, bottom = 16.dp)) {
        item {
            Surface(shape = RoundedCornerShape(14.dp), color = StatusWarning.copy(alpha = 0.10f), border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.35f))) {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Rounded.WarningAmber, null, tint = StatusWarning, modifier = Modifier.size(20.dp))
                    Text(
                        "Rooting needs an unlocked bootloader and a patched boot image. It can void your warranty and break banking apps. Back up your data first.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
        items(managers, key = { it.key }) { m -> RootCard(m, tasks) }
    }
}

@Composable
private fun RootCard(m: RootManager, tasks: List<DownloadTask>) {
    val context = LocalContext.current
    val color = managerColor(m.key)
    var usePre by remember(m.key) { mutableStateOf(m.stable == null) }
    val release = (if (usePre) m.prerelease else m.stable) ?: m.stable ?: m.prerelease!!
    var variants by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<DlItem?>(null) }
    val best = remember(release) { RootCatalog.bestAsset(release.assets) }
    val relTasks = tasks.filter { t -> release.assets.any { m.item(release, it).id == t.id } }
    val task = relTasks.firstOrNull { it.isActive } ?: relTasks.firstOrNull()

    pending?.let { item ->
        ConfirmDownloadDialog(item, onDismiss = { pending = null }, onConfirm = { RomDownloader.start(context, item); pending = null })
    }
    if (variants) VariantDialog(m, release, best, onDismiss = { variants = false }) { a ->
        variants = false
        val item = m.item(release, a)
        // start() ignores a finished download, so offer the file that is already there instead.
        val done = relTasks.firstOrNull { it.id == item.id && it.status == DlStatus.DONE }
        if (done == null) pending = item
        else if (done.usable) installApk(context, done.file)
        else android.widget.Toast.makeText(context, "Already downloaded - see Downloads", android.widget.Toast.LENGTH_SHORT).show()
    }
    if (notes) NotesDialog(m, release) { notes = false }

    Surface(
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(color.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                    Text(m.name.take(1).uppercase(), color = color, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(m.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(m.repo, style = MaterialTheme.typography.bodySmall, color = MiCyan, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.15f)) {
                    Text(m.kindLabel.uppercase(), color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(release.version, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (m.stable != null && m.prerelease != null) {
                    FilterChip(selected = !usePre, onClick = { usePre = false }, label = { Text("Stable") })
                    FilterChip(selected = usePre, onClick = { usePre = true }, label = { Text("Pre-release") })
                } else {
                    val c = if (release.prerelease) StatusWarning else StatusSuccess
                    Surface(shape = RoundedCornerShape(50), color = c.copy(alpha = 0.15f)) {
                        Text(if (release.prerelease) "PRE-RELEASE" else "STABLE", color = c, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
                    }
                }
            }

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InfoChip(Icons.Rounded.CalendarMonth, prettyDate(release.published.take(10)))
                if (best != null) InfoChip(Icons.Rounded.Storage, formatSize(best.size))
                if (release.assets.sumOf { it.downloads } > 0) InfoChip(Icons.Rounded.Download, compact(release.assets.sumOf { it.downloads }))
                if (release.assets.size > 1) InfoChip(Icons.Rounded.Memory, "${release.assets.size} builds")
            }

            if (task == null) {
                Button(
                    onClick = { if (best != null) pending = m.item(release, best) else variants = true },
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(if (best != null) Icons.Rounded.Download else Icons.Rounded.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text(if (best != null) "Download · ${formatSize(best.size)}" else "Choose build for your phone")
                }
            } else TaskStrip(task) // retry keeps the exact build that was chosen

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (release.assets.size > 1) TextButton(onClick = { variants = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Icon(Icons.Rounded.Tune, null, Modifier.size(15.dp)); Spacer(Modifier.width(5.dp)); Text("Choose build")
                }
                if (release.changelog.isNotBlank()) TextButton(onClick = { notes = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.Article, null, Modifier.size(15.dp)); Spacer(Modifier.width(5.dp)); Text("What's new")
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = {
                    openLink(context, release.page.ifBlank { m.homepage })
                }, modifier = Modifier.size(36.dp)) { Icon(Icons.AutoMirrored.Rounded.OpenInNew, "Open on GitHub", Modifier.size(18.dp)) }
            }
        }
    }
}

@Composable
private fun VariantDialog(m: RootManager, r: RootRelease, best: RootAsset?, onDismiss: () -> Unit, onPick: (RootAsset) -> Unit) {
    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Memory, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)) },
        title = { Text("Choose a build") },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${m.name} ${r.version}. Your phone: ${android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                r.assets.forEach { a ->
                    Surface(
                        onClick = { onPick(a) }, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        border = if (a == best) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null
                    ) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(a.name, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                            Text(
                                formatSize(a.size) + if (a == best) " · recommended" else "",
                                style = MaterialTheme.typography.bodySmall, color = if (a == best) StatusSuccess else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

/** GitHub release notes without the "by @user in https://…" noise. */
private fun cleanNotes(raw: String): String = raw.replace("\r", "").lines().map { l ->
    l.replace(Regex("\\s+by @\\S+ in https?://\\S+"), "").replace(Regex("https?://\\S+"), "")
        .replace(Regex("\\s*\\(\\s*\\)"), "").replace(Regex("\\s*\\($"), "").trimEnd()
}.filter { it.isNotBlank() && !it.startsWith("**Full Changelog**") }.joinToString("\n")
    .replace(Regex("^#+\\s*", RegexOption.MULTILINE), "").replace("* ", "• ").trim()

@Composable
private fun NotesDialog(m: RootManager, r: RootRelease, onDismiss: () -> Unit) {
    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Rounded.Article, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)) },
        title = { Text("${m.name} ${r.version}") },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(cleanNotes(r.changelog).ifBlank { "No release notes." }.take(6000), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
