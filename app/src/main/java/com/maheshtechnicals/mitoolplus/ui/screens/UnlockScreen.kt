package com.maheshtechnicals.mitoolplus.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.UnlockStepState
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UnlockScreen(
    device: ConnectedDevice,
    account: MiAccountSession,
    state: UnlockStepState,
    onOpenWebLogin: () -> Unit,
    onSignIn: (String, DataCenterRegion) -> Unit,
    onSignOut: () -> Unit,
    onScanUsb: () -> Unit,
    onFetchToken: () -> Unit,
    onTokenCopied: () -> Unit
) {
    var accountInput by remember { mutableStateOf(account.userId) }
    var selectedRegion by remember { mutableStateOf(account.region) }
    var regionDropdownExpanded by remember { mutableStateOf(false) }
    var showManualEntry by remember { mutableStateOf(false) }
    var showConfirmUnlockDialog by remember { mutableStateOf(false) }

    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(account.region, account.isSignedIn, account.userId) {
        selectedRegion = account.region
        if (!account.isSignedIn) {
            accountInput = account.userId
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        SectionHeader(
            title = "Bootloader Unlock",
            subtitle = "Guided 3-step Xiaomi / HyperOS unlock workflow"
        )

        StatusBanner(
            message = state.errorMessage ?: state.statusMessage,
            isError = state.errorMessage != null,
            isSuccess = state.isUnlockedSuccess
        )

        // Step 1: Mi Account & Region
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (account.isSignedIn) Icons.Rounded.CheckCircle else Icons.Rounded.LooksOne,
                        contentDescription = null,
                        tint = if (account.isSignedIn) StatusSuccess else MiOrange
                    )
                    Text("Step 1 · Mi Account & Server Region", style = MaterialTheme.typography.titleMedium)
                }

                if (account.isSignedIn) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(account.displayName, style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Data Center: ${account.region.displayName} • ${account.verificationMethod}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (account.hasCommunityToken) {
                                Text(
                                    "Unlock Token Linked (${XiaomiCookieParser.maskTokenPreview(account.communityToken)})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = StatusSuccess
                                )
                            }
                        }
                        TextButton(onClick = onSignOut) {
                            Text("Sign Out")
                        }
                    }
                    if (!account.hasCommunityToken) {
                        OutlinedButton(
                            onClick = onOpenWebLogin,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Link Xiaomi WebView Token")
                        }
                    }
                } else {
                    Button(
                        onClick = onOpenWebLogin,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Sign in with Xiaomi Account (WebView)")
                    }

                    TextButton(
                        onClick = { showManualEntry = !showManualEntry },
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    ) {
                        Text(if (showManualEntry) "Hide Manual Account ID" else "Or Enter Account ID Manually")
                    }

                    if (showManualEntry) {
                        OutlinedTextField(
                            value = accountInput,
                            onValueChange = { accountInput = it },
                            label = { Text("Mi Account ID, Email, or Phone") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        )

                        ExposedDropdownMenuBox(
                            expanded = regionDropdownExpanded,
                            onExpandedChange = { regionDropdownExpanded = !regionDropdownExpanded }
                        ) {
                            OutlinedTextField(
                                value = selectedRegion.displayName,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("Data Center Zone") },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(regionDropdownExpanded) },
                                modifier = Modifier
                                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                                    .fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            )
                            ExposedDropdownMenu(
                                expanded = regionDropdownExpanded,
                                onDismissRequest = { regionDropdownExpanded = false }
                            ) {
                                DataCenterRegion.entries.forEach { region ->
                                    DropdownMenuItem(
                                        text = { Text("${region.displayName} (${region.host})") },
                                        onClick = {
                                            selectedRegion = region
                                            regionDropdownExpanded = false
                                        }
                                    )
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                keyboardController?.hide()
                                onSignIn(accountInput, selectedRegion)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("Save Manual Account Session")
                        }
                    }
                }
            }
        }

        // Step 2: Fastboot USB Device
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val ready = device.mode == ConnectionMode.FASTBOOT
                    Icon(
                        imageVector = if (ready) Icons.Rounded.CheckCircle else Icons.Rounded.LooksTwo,
                        contentDescription = null,
                        tint = if (ready) StatusSuccess else MiOrange
                    )
                    Text("Step 2 · Connect in Fastboot Mode", style = MaterialTheme.typography.titleMedium)
                }

                Text(
                    text = if (device.mode == ConnectionMode.FASTBOOT) {
                        "Connected: ${device.codename.uppercase()} (Serial: ${device.serialNumber})"
                    } else {
                        "Power off target phone, hold Volume Down + Power until Fastboot appears, then connect via USB OTG."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedButton(
                    onClick = onScanUsb,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Detect Fastboot Device")
                }
            }
        }

        // Step 3: Fetch Token & Unlock
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.Looks3, contentDescription = null, tint = MiOrange)
                    Text("Step 3 · Retrieve Token & Unlock", style = MaterialTheme.typography.titleMedium)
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
                                text = "Token: ${device.rawToken.take(28)}...",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = {
                                    clipboardManager.setText(AnnotatedString(device.rawToken))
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
                    enabled = !state.isWorking,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                ) {
                    if (state.isWorking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Icon(Icons.Rounded.LockOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isWorking) "Reading Device Token..." else "Fetch Token & Unlock Bootloader")
                }
            }
        }
    }

    if (showConfirmUnlockDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmUnlockDialog = false },
            icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusDanger) },
            title = { Text("Factory Reset Warning") },
            text = {
                Text("Unlocking the bootloader will erase all user data on the target Xiaomi device. Back up important files before proceeding.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmUnlockDialog = false
                        onFetchToken()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDanger)
                ) {
                    Text("Continue")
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
