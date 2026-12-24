package com.maheshtechnicals.mitoolplus.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.Article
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
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val ModuleAccent = Color(0xFFF472B6)

private sealed interface ModState {
    data object Loading : ModState
    data class Ready(val mods: List<ModuleInfo>) : ModState
    data class Failed(val message: String) : ModState
}

private fun day(epoch: Long) = if (epoch <= 0) "" else prettyDate(java.time.Instant.ofEpochSecond(epoch).toString().take(10))

private val featureLabels = mapOf(
    "service" to "late_start", "post_fs_data" to "post-fs-data", "resetprop" to "resetprop", "apks" to "APKs",
    "action" to "Action", "sepolicy" to "sepolicy", "webroot" to "WebUI", "modconf" to "Config"
)

/** Magisk / KernelSU / APatch modules from the Magisk Modules Alt Repo (modules.json via jsDelivr). */
@Composable
fun ModulesDownloadScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf<ModState>(ModState.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(ModuleCatalog.Sort.LATEST) }
    var verifiedOnly by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)

    LaunchedEffect(reload) {
        state = ModState.Loading
        state = try {
            val mods = ModuleCatalog.load(context, forceRefresh = reload > 0)
            withContext(Dispatchers.IO) { RomDownloader.restore(context, ModuleCatalog.allItems(mods)) }
            ModState.Ready(mods)
        } catch (e: Exception) { ModState.Failed(e.message ?: "Could not load the module list") }
    }

    Column(Modifier.fillMaxSize()) {
        HubTopBar("Modules", "Magisk · KernelSU · APatch — Alt Repo", onBack, { reload++ })
        BrowseDownloadsLayout(setOf(DlKind.MODULE), { _, _, _ -> }) {
            ModulesBrowse(state, query, { query = it }, sort, { sort = it }, verifiedOnly, { verifiedOnly = it }) { reload++ }
        }
    }
}

@Composable
private fun ModulesBrowse(
    state: ModState, query: String, onQuery: (String) -> Unit,
    sort: ModuleCatalog.Sort, onSort: (ModuleCatalog.Sort) -> Unit,
    verifiedOnly: Boolean, onVerified: (Boolean) -> Unit, onRetry: () -> Unit
) {
    val context = LocalContext.current
    val tasks by RomDownloader.tasks.collectAsState()
    var pending by remember { mutableStateOf<DlItem?>(null) }
    pending?.let { item ->
        ConfirmDownloadDialog(item, onDismiss = { pending = null }, onConfirm = { RomDownloader.start(context, item); pending = null })
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = query, onValueChange = onQuery, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            placeholder = { Text("Search modules, authors, categories", maxLines = 1) },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Close, "Clear") } },
            shape = RoundedCornerShape(14.dp)
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ModuleCatalog.Sort.entries.forEach { s ->
                FilterChip(selected = sort == s, onClick = { onSort(s) }, label = { Text(s.label) })
            }
            VerticalDivider(Modifier.height(24.dp).padding(horizontal = 2.dp))
            FilterChip(
                selected = verifiedOnly, onClick = { onVerified(!verifiedOnly) }, label = { Text("Verified") },
                leadingIcon = { Icon(Icons.Rounded.Verified, null, Modifier.size(16.dp)) }
            )
        }
        when (state) {
            ModState.Loading -> LoadingBox("Loading modules…")
            is ModState.Failed -> ErrorBox(state.message, onRetry)
            is ModState.Ready -> {
                val results by produceState(emptyList<ModuleInfo>(), state, query, sort, verifiedOnly) {
                    value = withContext(Dispatchers.Default) { ModuleCatalog.search(state.mods, query, sort, verifiedOnly) }
                }
                Text(
                    "${results.size} module${if (results.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (results.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No module found for this search.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(results, key = { it.id }) { m -> ModuleCard(m, tasks) { pending = it } }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModuleCard(m: ModuleInfo, tasks: List<DownloadTask>, onGet: (DlItem) -> Unit) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var versions by remember { mutableStateOf(false) }
    val latest = m.latest!!
    val latestItem = m.item(latest)
    val mine = tasks.filter { t -> m.versions.any { m.item(it).id == t.id } }
    // The card stands for the current version: a finished older one must not hide its Download button.
    val task = mine.firstOrNull { it.isActive } ?: mine.firstOrNull { it.id == latestItem.id }
    fun open(url: String) = openLink(context, url)

    if (versions) VersionsDialog(m, tasks, onDismiss = { versions = false }) { v -> versions = false; onGet(m.item(v)) }

    Surface(
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(ModuleAccent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Extension, null, tint = ModuleAccent, modifier = Modifier.size(24.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(m.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (m.verified) Icon(Icons.Rounded.Verified, "Verified", tint = StatusSuccess, modifier = Modifier.size(16.dp))
                    }
                    Text(if (m.author.isNotBlank()) "by ${m.author}" else m.id, style = MaterialTheme.typography.bodySmall, color = MiCyan, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Surface(shape = RoundedCornerShape(50), color = ModuleAccent.copy(alpha = 0.15f)) {
                    Text(
                        latest.version.ifBlank { "v${latest.versionCode}" }.take(14), color = ModuleAccent,
                        style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp), maxLines = 1
                    )
                }
            }

            if (m.description.isNotBlank()) {
                Text(
                    m.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickableNoRipple { expanded = !expanded }
                )
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (m.sizeBytes > 0) InfoChip(Icons.Rounded.Storage, formatSize(m.sizeBytes))
                if (m.stars > 0) InfoChip(Icons.Rounded.Star, "${m.stars}")
                if (latest.timestamp > 0) InfoChip(Icons.Rounded.CalendarMonth, day(latest.timestamp))
                if (m.minApi > 0 || m.maxApi > 0) InfoChip(Icons.Rounded.Android, "API ${if (m.minApi > 0) m.minApi else "?"}${if (m.maxApi > 0) "–${m.maxApi}" else "+"}")
                if (m.versions.size > 1) InfoChip(Icons.Rounded.History, "${m.versions.size} versions")
                if (m.license.isNotBlank()) InfoChip(Icons.Rounded.Gavel, m.license)
                m.features.mapNotNull { featureLabels[it] }.take(4).forEach { InfoChip(Icons.Rounded.Bolt, it) }
                m.categories.take(3).forEach { InfoChip(Icons.AutoMirrored.Rounded.Label, it) }
            }

            if (task == null) {
                Button(onClick = { onGet(latestItem) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Rounded.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text("Download${if (m.sizeBytes > 0) " · ${formatSize(m.sizeBytes)}" else ""}")
                }
            } else TaskStrip(task)

            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                if (m.versions.size > 1) TextButton(onClick = { versions = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Icon(Icons.Rounded.History, null, Modifier.size(15.dp)); Spacer(Modifier.width(5.dp)); Text("Versions")
                }
                Spacer(Modifier.weight(1f))
                if (m.readme.isNotBlank()) IconButton(onClick = { open(readmePageUrl(m.readme)) }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.Article, "Readme", Modifier.size(18.dp))
                }
                if (m.support.isNotBlank()) IconButton(onClick = { open(m.support) }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.SupportAgent, "Support", Modifier.size(18.dp))
                }
                if (m.donate.isNotBlank()) IconButton(onClick = { open(m.donate) }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Favorite, "Donate", Modifier.size(18.dp), tint = StatusWarning)
                }
            }
        }
    }
}

@Composable
private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier =
    this.then(Modifier.clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null, onClick = onClick))

@Composable
private fun VersionsDialog(m: ModuleInfo, tasks: List<DownloadTask>, onDismiss: () -> Unit, onPick: (ModuleVersion) -> Unit) {
    var changelog by remember { mutableStateOf<ModuleVersion?>(null) }
    val context = LocalContext.current
    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.History, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)) },
        title = { Text("${m.name} versions") },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                m.versions.forEachIndexed { i, v ->
                    val id = m.item(v).id
                    val existing = tasks.firstOrNull { it.id == id }
                    val have = existing?.status == DlStatus.DONE
                    Surface(
                        onClick = {
                            // start() ignores a finished download, so a downloaded version is shared instead.
                            when {
                                existing == null -> onPick(v)
                                have -> shareFile(context, existing.file)
                                else -> { RomDownloader.start(context, existing.item); onDismiss() } // resumes; no-op while running
                            }
                        }, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        border = if (i == 0) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null
                    ) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(v.version.ifBlank { "v${v.versionCode}" }, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                                Text(
                                    listOfNotNull(day(v.timestamp).ifBlank { null }, if (i == 0) "latest" else null, if (have) "downloaded · tap to share" else null).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall, color = if (i == 0) StatusSuccess else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (v.changelog.isNotBlank()) IconButton(onClick = {
                                if (v.changelog.startsWith("http")) openLink(context, v.changelog) else changelog = v
                            }, modifier = Modifier.size(36.dp)) { Icon(Icons.AutoMirrored.Rounded.Article, "Changelog", Modifier.size(18.dp)) }
                            Icon(if (have) Icons.Rounded.Share else Icons.Rounded.Download, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
    changelog?.let { v ->
        MiAlertDialog(
            onDismissRequest = { changelog = null },
            title = { Text("Changelog ${v.version}") },
            text = { Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) { Text(v.changelog.take(5000), style = MaterialTheme.typography.bodySmall) } },
            confirmButton = { TextButton(onClick = { changelog = null }) { Text("Close") } }
        )
    }
}
