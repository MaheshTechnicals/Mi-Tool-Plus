package com.maheshtechnicals.mitoolplus.ui.screens

import kotlinx.coroutines.launch
import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.UnlockStepState
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning

@Composable
fun UnlockScreen(
    device: ConnectedDevice,
    account: MiAccountSession,
    state: UnlockStepState,
    onOpenWebLogin: () -> Unit,
    onRefreshUnlockSession: () -> Unit,
    onRegionChange: (DataCenterRegion) -> Unit,
    onSignOut: () -> Unit,
    onScanUsb: () -> Unit,
    onFetchTokenAndUnlock: () -> Unit,
    onTokenCopied: () -> Unit,
    permission: AccountApplyState,
    hasCommunityToken: Boolean,
    waitEndMs: Long,
    onRefreshPermission: () -> Unit,
    onOpenMiApply: () -> Unit,
    onIdCopied: () -> Unit
) {
    // Ask Xiaomi once per account for the unlock permission, so the card is filled without a tap.
    LaunchedEffect(account.userId, hasCommunityToken) {
        if (account.isSignedIn && hasCommunityToken && permission == AccountApplyState.NotChecked) onRefreshPermission()
    }
    var showConfirmUnlockDialog by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(true) }
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()

    val accountReady = account.isSignedIn && (account.hasUnlockServiceSession || account.hasPassportSession)
    val fastbootReady = device.mode == ConnectionMode.FASTBOOT
    val isUnlocked = state.isUnlockedSuccess || device.bootloaderUnlocked == true

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        SectionHeader(
            title = "Bootloader Unlock",
            subtitle = "Official signed Xiaomi Unlock API + USB OTG Fastboot workflow"
        )

        // Compact 3-Step Pipeline Indicator
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PipelinePill(
                index = "1",
                label = "WebView SSO",
                done = accountReady,
                active = !accountReady,
                modifier = Modifier.weight(1f)
            )
            PipelinePill(
                index = "2",
                label = "Fastboot USB",
                done = fastbootReady,
                active = accountReady && !fastbootReady,
                modifier = Modifier.weight(1f)
            )
            PipelinePill(
                index = "3",
                label = "Sign & Unlock",
                done = isUnlocked,
                active = accountReady && fastbootReady && !isUnlocked,
                modifier = Modifier.weight(1f)
            )
        }

        StatusBanner(
            message = state.errorMessage ?: state.statusMessage,
            isError = state.errorMessage != null,
            isSuccess = isUnlocked
        )

        if (state.waitHoursRemaining != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = StatusWarning.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(Icons.Rounded.HourglassTop, contentDescription = null, tint = StatusWarning)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Xiaomi Cooldown: ${state.waitHoursRemaining}h Remaining",
                            style = MaterialTheme.typography.titleSmall,
                            color = StatusWarning
                        )
                        Text(
                            text = "Your WebView SSO session stays saved. Do NOT re-add the account in Developer Options or the timer will reset.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Step 1: Persistent WebView SSO Account & Data Center Region (Manual Login Removed)
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (accountReady) Icons.Rounded.CheckCircle else Icons.Rounded.LooksOne,
                        contentDescription = null,
                        tint = if (accountReady) StatusSuccess else MiOrange
                    )
                    Text("Step 1 · Xiaomi WebView Account", style = MaterialTheme.typography.titleMedium)
                }

                if (account.isSignedIn) {
                    AccountIdentity(
                        account = account,
                        signOutEnabled = !state.isWorking,
                        onSignOut = onSignOut,
                        onIdCopied = onIdCopied
                    )
                    Text(
                        "Persistent ${account.verificationMethod} • Zone: ${account.effectiveUnlockRegion.displayName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    UnlockEligibility(
                        permission = permission,
                        hasCommunityToken = hasCommunityToken,
                        waitEndMs = waitEndMs,
                        onRefresh = onRefreshPermission,
                        onOpenMiApply = onOpenMiApply
                    )

                    // Readiness Pills
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ReadinessChip(
                            label = when {
                                state.isCheckingAuth -> "Linking Unlock API..."
                                account.hasUnlockServiceSession -> "Unlock API Ready"
                                account.hasPassportSession -> "Passport SSO Active"
                                else -> "Re-Sign In Needed"
                            },
                            color = when {
                                state.isCheckingAuth -> MiCyan
                                account.hasUnlockServiceSession -> StatusSuccess
                                account.hasPassportSession -> MiCyan
                                else -> StatusWarning
                            }
                        )
                        ReadinessChip(
                            label = if (account.hasCommunityToken) "Mi Apply Linked" else "Community Optional",
                            color = if (account.hasCommunityToken) StatusSuccess else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    // Inline Data Center Zone Selector
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Unlock Server Region (Auto: ${account.detectedRegion?.displayName ?: "Global"})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DataCenterRegion.entries.forEach { reg ->
                                FilterChip(
                                    selected = account.region == reg,
                                    onClick = { onRegionChange(reg) },
                                    label = { Text(reg.displayName) }
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (account.hasPassportSession) {
                            OutlinedButton(
                                onClick = onRefreshUnlockSession,
                                enabled = !state.isCheckingAuth && !state.isWorking,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                if (state.isCheckingAuth) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("Verify Ticket")
                            }
                        }
                        OutlinedButton(
                            onClick = onOpenWebLogin,
                            enabled = !state.isWorking,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (account.hasPassportSession) "Re-Sign In" else "Sign In WebView")
                        }
                    }
                } else {
                    Text(
                        text = "Sign in once through Xiaomi's official WebView. Your Passport ticket, Data Center zone, and Unlock API credentials stay saved until unlock completes — no repeated login or second OTP.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onOpenWebLogin,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Sign in with Xiaomi Account (WebView)")
                    }
                }
            }
        }

        // Step 2: Fastboot USB OTG Connection
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (fastbootReady) Icons.Rounded.CheckCircle else Icons.Rounded.LooksTwo,
                        contentDescription = null,
                        tint = if (fastbootReady) StatusSuccess else MiOrange
                    )
                    Text("Step 2 · Connect Phone in Fastboot", style = MaterialTheme.typography.titleMedium)
                }

                if (fastbootReady) {
                    if (device.isUserspace) {
                        Text(
                            text = "This phone is in FastbootD. Reboot it to Bootloader before unlocking.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = StatusWarning
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "${device.codename.uppercase()} • ${device.usbDeviceName}",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "Serial: ${device.serialNumber}  •  Bootloader: ${
                                    when (device.bootloaderUnlocked) {
                                        true -> "UNLOCKED"
                                        false -> "LOCKED"
                                        null -> "Unknown"
                                    }
                                }  •  ARB: v${device.antiRollbackVersion}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    Text(
                        text = "1. Bind your account on the target phone: Settings -> Developer options -> Mi Unlock status -> Add account and device.\n2. Power off the phone, hold Volume Down + Power to enter Fastboot, and plug via USB-C OTG.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                OutlinedButton(
                    onClick = onScanUsb,
                    enabled = !state.isWorking,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (fastbootReady) "Re-Scan Fastboot Device" else "Detect Fastboot Device")
                }
            }
        }

        // Step 3: Server Sign & Fastboot Unlock + Live Log
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (isUnlocked) Icons.Rounded.Verified else Icons.Rounded.Looks3,
                            contentDescription = null,
                            tint = if (isUnlocked) StatusSuccess else MiOrange
                        )
                        Text("Step 3 · Verify & Unlock", style = MaterialTheme.typography.titleMedium)
                    }
                    if (state.unlockLogs.isNotEmpty()) {
                        TextButton(onClick = { showLogs = !showLogs }) {
                            Text(if (showLogs) "Hide Log" else "Show Log (${state.unlockLogs.size})")
                        }
                    }
                }

                if (state.activeStageLabel.isNotBlank() && state.isWorking) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = MiOrange
                    )
                    Text(
                        text = state.activeStageLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MiCyan
                    )
                }

                if (device.tokenAvailable) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Device Token: ${device.rawToken.take(28)}...",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = {
                                    clipboardScope.launch { clipboard.setClipEntry(sensitiveClip("Unlock token", device.rawToken).toClipEntry()) }
                                    onTokenCopied()
                                }
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy Token")
                            }
                        }
                    }
                }

                Button(
                    onClick = { showConfirmUnlockDialog = true },
                    enabled = !state.isWorking && !isUnlocked && account.isSignedIn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isUnlocked) StatusSuccess else MiOrange
                    )
                ) {
                    if (state.isWorking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Icon(
                            imageVector = if (isUnlocked) Icons.Rounded.LockOpen else Icons.Rounded.Security,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            isUnlocked -> "Bootloader Unlocked"
                            state.isWorking -> "Unlocking via Xiaomi Server..."
                            else -> "Verify Server & Unlock Bootloader"
                        }
                    )
                }

                AnimatedVisibility(visible = showLogs && state.unlockLogs.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Unlock Pipeline Log",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MiCyan
                            )
                            state.unlockLogs.takeLast(12).forEach { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showConfirmUnlockDialog) {
        MiAlertDialog(
            accent = StatusDanger,
            onDismissRequest = { showConfirmUnlockDialog = false },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
            title = { Text("Factory Reset & Wipe Warning") },
            text = {
                Text(
                    "Unlocking the bootloader via ${account.effectiveUnlockRegion.host} will permanently erase all user data on your Xiaomi device. Back up important data before continuing."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmUnlockDialog = false
                        onFetchTokenAndUnlock()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)
                ) {
                    Text("Erase & Unlock")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmUnlockDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun PipelinePill(
    index: String,
    label: String,
    done: Boolean,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val bg = when {
        done -> StatusSuccess.copy(alpha = 0.14f)
        active -> MiOrange.copy(alpha = 0.14f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    }
    val fg = when {
        done -> StatusSuccess
        active -> MiOrange
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (done) "✓ $label" else "$index. $label",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun ReadinessChip(label: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f))
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}
