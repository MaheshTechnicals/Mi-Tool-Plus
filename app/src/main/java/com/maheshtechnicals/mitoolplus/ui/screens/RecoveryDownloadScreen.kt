package com.maheshtechnicals.mitoolplus.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val RecoveryAccent = Color(0xFFA78BFA)

private fun sourceColor(source: String) = when (source) {
    "TWRP" -> MiCyan
    "OrangeFox" -> MiOrange
    else -> Color(0xFF34D399)
}

private sealed interface RecState {
    data object Loading : RecState
    data class Ready(val devices: List<RecoveryDevice>) : RecState
    data class Failed(val message: String) : RecState
}

/** Custom Recovery downloads (TWRP, OrangeFox, PBRP) from the Mi Tool Plus recoveries API. */
@Composable
fun RecoveryDownloadScreen(initialQuery: String, onBack: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf<RecState>(RecState.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf(initialQuery) }
    var source by remember { mutableStateOf<String?>(null) }
    var xiaomiOnly by remember { mutableStateOf(true) }
    BackHandler(onBack = onBack)

    LaunchedEffect(reload) {
        state = RecState.Loading
        state = try {
            val devices = RecoveryCatalog.load(context, forceRefresh = reload > 0)
            withContext(Dispatchers.IO) { RomDownloader.restore(context, RecoveryCatalog.allItems(devices)) }
            RecState.Ready(devices)
        } catch (e: Exception) { RecState.Failed(e.message ?: "Could not load the recovery list") }
    }

    Column(Modifier.fillMaxSize()) {
        HubTopBar("Custom Recovery", "TWRP · OrangeFox · PitchBlack — updated daily", onBack, { reload++ })
        BrowseDownloadsLayout(setOf(DlKind.CUSTOM_RECOVERY), { _, _, _ -> }) {
            RecoveryBrowse(state, query, { query = it }, source, { source = it }, xiaomiOnly, { xiaomiOnly = it }) { reload++ }
        }
    }
}

@Composable
private fun RecoveryBrowse(
    state: RecState, query: String, onQuery: (String) -> Unit,
    source: String?, onSource: (String?) -> Unit,
    xiaomiOnly: Boolean, onXiaomi: (Boolean) -> Unit, onRetry: () -> Unit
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
            placeholder = { Text("Search device or codename", maxLines = 1) },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Close, "Clear") } },
            shape = RoundedCornerShape(14.dp)
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = xiaomiOnly, onClick = { onXiaomi(true) }, label = { Text("Xiaomi · Redmi · POCO") })
            FilterChip(selected = !xiaomiOnly, onClick = { onXiaomi(false) }, label = { Text("All brands") })
            VerticalDivider(Modifier.height(24.dp).padding(horizontal = 2.dp))
            listOf<String?>(null, "TWRP", "OrangeFox", "PBRP").forEach { v ->
                FilterChip(selected = source == v, onClick = { onSource(v) }, label = { Text(v ?: "All recoveries") })
            }
        }
        when (state) {
            RecState.Loading -> LoadingBox("Loading recoveries…")
            is RecState.Failed -> ErrorBox(state.message, onRetry)
            is RecState.Ready -> {
                val results by produceState(emptyList<RecoveryDevice>(), state, query, source, xiaomiOnly) {
                    value = withContext(Dispatchers.Default) { RecoveryCatalog.search(state.devices, query, source, xiaomiOnly) }
                }
                Text(
                    "${results.size} device${if (results.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (results.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No recovery found for this search.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (xiaomiOnly) TextButton(onClick = { onXiaomi(false) }) { Text("Search all brands") }
                    }
                } else LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(results, key = { it.codename }) { d ->
                        DeviceRecoveryCard(d, source, tasks, onGet = { pending = it })
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceRecoveryCard(device: RecoveryDevice, source: String?, tasks: List<DownloadTask>, onGet: (DlItem) -> Unit) {
    val context = LocalContext.current
    val builds = device.builds.filter { source == null || it.source == source }
    Surface(
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(RecoveryAccent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.PhoneAndroid, null, tint = RecoveryAccent, modifier = Modifier.size(24.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(device.name.ifBlank { device.codename }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(device.codename, style = MaterialTheme.typography.bodySmall, color = MiCyan, fontFamily = FontFamily.Monospace)
                }
                if (device.brand.isNotBlank()) Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceVariant) {
                    Text(
                        device.brand.uppercase(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            builds.forEachIndexed { i, b ->
                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                BuildRow(device, b, tasks.firstOrNull { it.id == device.item(b).id }, onGet)
            }
            val page = builds.firstNotNullOfOrNull { it.infoPage }
            if (page != null) TextButton(
                onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
            ) {
                Icon(Icons.Rounded.OpenInNew, null, Modifier.size(15.dp)); Spacer(Modifier.width(6.dp)); Text("Install guide & details")
            }
        }
    }
}

@Composable
private fun BuildRow(device: RecoveryDevice, b: RecoveryBuild, task: DownloadTask?, onGet: (DlItem) -> Unit) {
    val color = sourceColor(b.source)
    val item = device.item(b)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(shape = RoundedCornerShape(8.dp), color = color.copy(alpha = 0.16f), modifier = Modifier.width(88.dp)) {
                Text(b.source, color = color, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(b.version.ifBlank { b.fileName }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        b.channel, if (b.sizeBytes > 0) formatSize(b.sizeBytes) else null,
                        b.date.takeIf { it.isNotBlank() }?.let { prettyDate(it) }, if (b.archived) "Archived" else null
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = if (b.archived) StatusWarning else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (task == null) FilledTonalButton(onClick = { onGet(item) }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(Icons.Rounded.Download, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Get")
            }
        }
        if (task != null) TaskStrip(task, onRetry = { onGet(item) })
    }
}
