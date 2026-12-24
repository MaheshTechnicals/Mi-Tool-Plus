package com.maheshtechnicals.mitoolplus.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.BuildConfig
import com.maheshtechnicals.mitoolplus.core.AppUpdater
import com.maheshtechnicals.mitoolplus.core.UpdateInfo
import com.maheshtechnicals.mitoolplus.core.UpdateState
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess

private fun mb(bytes: Long) = "%.1f MB".format(bytes / 1_048_576.0)

/** Shown automatically on app start when a newer release exists. */
@Composable
fun UpdateDialogHost() {
    val state by AppUpdater.state.collectAsState()
    val dismissed by AppUpdater.dialogDismissed.collectAsState()
    if (dismissed) return
    val context = LocalContext.current
    when (val s = state) {
        is UpdateState.Available -> UpdateDialog(
            info = s.info,
            body = { Text("Download size: ${mb(s.info.apkSize)}", color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirm = { Button(onClick = { AppUpdater.download(context) }) { Text("Update now") } },
            dismiss = { TextButton(onClick = AppUpdater::dismissDialog) { Text("Later") } }
        )
        is UpdateState.Downloading -> UpdateDialog(
            info = s.info,
            body = { DownloadProgress(s) },
            confirm = {},
            dismiss = { TextButton(onClick = AppUpdater::cancelDownload) { Text("Cancel") } }
        )
        is UpdateState.ReadyToInstall -> UpdateDialog(
            info = s.info,
            body = { InstallHint() },
            confirm = { InstallButton() },
            dismiss = { TextButton(onClick = AppUpdater::dismissDialog) { Text("Later") } }
        )
        // A failed download or verification must say why instead of just closing the popup. Errors without a
        // release (a failed check) stay on the Settings card.
        is UpdateState.Error -> s.info?.let { info ->
            UpdateDialog(
                info = info,
                body = { StatusLine(false, s.message) },
                confirm = { Button(onClick = { AppUpdater.download(context) }) { Text("Retry") } },
                dismiss = { TextButton(onClick = AppUpdater::dismissDialog) { Text("Later") } }
            )
        } ?: Unit
        else -> Unit
    }
}

@Composable
private fun UpdateDialog(
    info: UpdateInfo,
    body: @Composable () -> Unit,
    confirm: @Composable () -> Unit,
    dismiss: @Composable () -> Unit
) {
    MiAlertDialog(
        onDismissRequest = AppUpdater::dismissDialog,
        icon = {
            Icon(Icons.Rounded.SystemUpdate, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        },
        title = { Text("Update available: v${info.version}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("You have v${BuildConfig.VERSION_NAME}.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                body()
                if (info.notes.isNotBlank()) {
                    Text("What's new", style = MaterialTheme.typography.titleSmall)
                    Text(info.notes.take(900), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = confirm,
        dismissButton = dismiss
    )
}

@Composable
private fun DownloadProgress(s: UpdateState.Downloading) {
    val fraction = if (s.total > 0) (s.downloaded.toFloat() / s.total).coerceIn(0f, 1f) else 0f
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (s.total > 0) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(
            "Downloading… ${mb(s.downloaded)}" + if (s.total > 0) " / ${mb(s.total)}" else "",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun InstallHint() {
    val context = LocalContext.current
    Text(
        if (AppUpdater.canInstall(context)) "Download complete. Tap Install to finish updating."
        else "Download complete. Android needs your permission to install updates from Mi Tool Plus. Tap Install, then allow it.",
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun InstallButton() {
    val context = LocalContext.current
    Button(onClick = {
        if (AppUpdater.canInstall(context)) AppUpdater.install(context)
        else AppUpdater.openInstallPermissionSettings(context)
    }) { Text("Install") }
}

/** "App updates" card for the Settings screen. */
@Composable
fun UpdateSettingsCard() {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsState()
    Surface(
        // Nothing inside stretches on its own, so without this the card is narrower than its neighbours.
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("App updates", style = MaterialTheme.typography.titleMedium)
            Text(
                "Installed: v${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            when (val s = state) {
                UpdateState.Checking -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("Checking for updates…")
                }
                UpdateState.UpToDate -> StatusLine(true, "You're on the latest version.")
                is UpdateState.Error -> StatusLine(false, s.message)
                is UpdateState.Available -> Text("v${s.info.version} is available (${mb(s.info.apkSize)}).")
                is UpdateState.Downloading -> DownloadProgress(s)
                is UpdateState.ReadyToInstall -> InstallHint()
                UpdateState.Idle -> Unit
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (val s = state) {
                    is UpdateState.Available -> Button(onClick = { AppUpdater.download(context) }, shape = RoundedCornerShape(12.dp)) { Text("Download update") }
                    is UpdateState.Downloading -> OutlinedButton(onClick = AppUpdater::cancelDownload, shape = RoundedCornerShape(12.dp)) { Text("Cancel") }
                    is UpdateState.ReadyToInstall -> InstallButton()
                    is UpdateState.Error -> {
                        if (s.info != null) Button(onClick = { AppUpdater.download(context) }, shape = RoundedCornerShape(12.dp)) { Text("Retry download") }
                        OutlinedButton(onClick = { AppUpdater.check(silent = false) }, shape = RoundedCornerShape(12.dp)) { Text("Check again") }
                    }
                    UpdateState.Checking -> Unit
                    else -> OutlinedButton(onClick = { AppUpdater.check(silent = false) }, shape = RoundedCornerShape(12.dp)) { Text("Check for updates") }
                }
            }
        }
    }
}

@Composable
private fun StatusLine(ok: Boolean, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline, null,
            tint = if (ok) StatusSuccess else StatusDanger, modifier = Modifier.size(18.dp)
        )
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
