package com.maheshtechnicals.mitoolplus.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.UNKNOWN_USER_ID
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Name of the signed-in account, its ID hidden until asked for, and Sign Out. */
@Composable
internal fun AccountIdentity(
    account: MiAccountSession,
    signOutEnabled: Boolean,
    onSignOut: () -> Unit,
    onIdCopied: () -> Unit
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    // Deliberately not saved: leaving the screen hides the ID again.
    var showId by remember(account.userId) { mutableStateOf(false) }
    val hasId = account.userId.isNotBlank() && account.userId != UNKNOWN_USER_ID

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(44.dp).background(MiOrange.copy(alpha = 0.16f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Person, contentDescription = null, tint = MiOrange, modifier = Modifier.size(26.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                account.displayName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (hasId) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "ID " + if (showId) account.userId else "••••••••",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    IconButton(onClick = { showId = !showId }, modifier = Modifier.size(36.dp)) {
                        Icon(
                            if (showId) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showId) "Hide account ID" else "Show account ID",
                            tint = MiCyan,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch { clipboard.setClipEntry(sensitiveClip("Mi account ID", account.userId).toClipEntry()) }
                            onIdCopied()
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ContentCopy,
                            contentDescription = "Copy account ID",
                            tint = MiCyan,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
        TextButton(onClick = onSignOut, enabled = signOutEnabled) { Text("Sign Out") }
    }
}

/**
 * What Xiaomi says about unlocking with this account: the Mi Community permission, and the waiting period the unlock
 * server asked for on the last attempt.
 */
@Composable
internal fun UnlockEligibility(
    permission: AccountApplyState,
    hasCommunityToken: Boolean,
    waitEndMs: Long,
    onRefresh: () -> Unit,
    onOpenMiApply: () -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val (title, detail, color) = when {
        !hasCommunityToken -> Triple("Unlock permission: not checked", "Needs a Mi Community sign-in (see Mi Apply).", muted)
        else -> permissionText(permission, muted)
    }
    StatusRow(Icons.Rounded.LockOpen, title, detail, color) {
        when {
            !hasCommunityToken || permission == AccountApplyState.ReadyToApply ->
                TextButton(onClick = onOpenMiApply) { Text("Mi Apply") }
            permission != AccountApplyState.Checking ->
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Check permission again", tint = MiCyan)
                }
        }
    }

    if (waitEndMs > 0L) {
        val now by produceState(System.currentTimeMillis(), waitEndMs) {
            while (value < waitEndMs) {
                delay(1_000L)
                value = System.currentTimeMillis()
            }
        }
        val left = waitEndMs - now
        val until = remember(waitEndMs) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(waitEndMs))
        }
        if (left > 0L) {
            StatusRow(Icons.Rounded.HourglassTop, "Waiting time: ${waitLeft(left)} left", "You can unlock after $until.", StatusWarning)
        } else {
            StatusRow(Icons.Rounded.HourglassTop, "Waiting time is over", "Try the unlock again now.", StatusSuccess)
        }
    }
}

@Composable
private fun permissionText(permission: AccountApplyState, muted: Color): Triple<String, String, Color> = when (permission) {
    is AccountApplyState.Approved ->
        Triple("Unlock permission: approved", "Valid until ${permission.until}.", StatusSuccess)
    AccountApplyState.ReadyToApply ->
        Triple("Unlock permission: not applied yet", "This account can apply now.", MiCyan)
    is AccountApplyState.Blocked ->
        Triple("Unlock permission: blocked", "You can apply again after ${permission.until}.", StatusWarning)
    AccountApplyState.AccountTooNew ->
        Triple("Unlock permission: account too new", "Xiaomi asks for an account older than 30 days.", StatusWarning)
    AccountApplyState.TokenExpired ->
        Triple("Unlock permission: session expired", "Sign in again to check it.", StatusDanger)
    AccountApplyState.Checking -> Triple("Checking unlock permission…", "", MiCyan)
    is AccountApplyState.Unknown -> Triple("Unlock permission: unclear", permission.note, StatusWarning)
    AccountApplyState.NotChecked -> Triple("Unlock permission: not checked", "", muted)
}

/** "6d 23h", "5h 12m" or "3m 20s". */
internal fun waitLeft(millis: Long): String {
    val seconds = millis.coerceAtLeast(0L) / 1000
    val days = seconds / 86_400
    val hours = seconds % 86_400 / 3_600
    val minutes = seconds % 3_600 / 60
    return when {
        days > 0 -> "${days}d ${hours}h"
        hours > 0 -> "${hours}h ${minutes}m"
        else -> "${minutes}m ${seconds % 60}s"
    }
}

@Composable
private fun StatusRow(
    icon: ImageVector,
    title: String,
    detail: String,
    color: Color,
    action: @Composable () -> Unit = {}
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = color.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (detail.isNotBlank()) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            action()
        }
    }
}

/** Keeps the copied value out of the Android 13+ clipboard preview. */
internal fun sensitiveClip(label: String, value: String): ClipData = ClipData.newPlainText(label, value).apply {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
}
