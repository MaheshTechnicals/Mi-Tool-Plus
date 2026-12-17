package com.maheshtechnicals.mitoolplus.ui.screens

import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.BuildConfig
import com.maheshtechnicals.mitoolplus.R
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.theme.AppThemeMode
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.core.AppLanguage
import androidx.compose.ui.res.stringResource

@Composable
fun SettingsScreen(
    themeMode: AppThemeMode,
    appLanguage: AppLanguage,
    account: MiAccountSession,
    onThemeChange: (AppThemeMode) -> Unit,
    onLanguageChange: (AppLanguage) -> Unit,
    onRegionChange: (DataCenterRegion) -> Unit,
    onOpenWebLogin: () -> Unit,
    onSignOut: () -> Unit
) {
    val settingsContext = LocalContext.current
    var showNoticesDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        SectionHeader(
            title = stringResource(R.string.settings),
            subtitle = "Appearance, server region & Xiaomi account session"
        )

        // Language Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(stringResource(R.string.language), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.language_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                var expandedLanguages by remember { mutableStateOf(false) }
                val primaryLanguages = listOf(
                    AppLanguage.SYSTEM,
                    AppLanguage.ENGLISH,
                    AppLanguage.VIETNAMESE,
                    AppLanguage.CHINESE,
                    AppLanguage.SPANISH,
                    AppLanguage.FRENCH,
                    AppLanguage.HINDI,
                    AppLanguage.ARABIC
                )
                val languages = if (expandedLanguages) AppLanguage.entries else primaryLanguages
                languages.chunked(3).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        row.forEach { language ->
                            FilterChip(
                                selected = appLanguage == language,
                                onClick = { onLanguageChange(language) },
                                label = { Text(language.nativeName) }
                            )
                        }
                    }
                }
                TextButton(onClick = { expandedLanguages = !expandedLanguages }) {
                    Text(
                        if (expandedLanguages) stringResource(R.string.show_fewer_languages)
                        else stringResource(R.string.show_all_languages)
                    )
                }
            }
        }

        // Xiaomi Account Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Xiaomi Account Session", style = MaterialTheme.typography.titleMedium)
                if (account.isSignedIn) {
                    Text(
                        text = "${account.displayName} (${account.verificationMethod})",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        text = if (account.hasUnlockServiceSession || account.hasPassportSession) {
                            "Unlock SSO: Ready (${account.effectiveUnlockRegion.displayName})"
                        } else {
                            "Unlock SSO: Re-Sign In via WebView needed"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (account.hasUnlockServiceSession || account.hasPassportSession) StatusSuccess else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (account.hasCommunityToken) {
                            "Community Token: ${XiaomiCookieParser.maskTokenPreview(account.communityToken)}"
                        } else {
                            "Community Token: Optional / Not linked yet"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (account.hasCommunityToken) StatusSuccess else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onOpenWebLogin,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Re-Sign In")
                        }
                        OutlinedButton(
                            onClick = onSignOut,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Sign Out")
                        }
                    }
                } else {
                    Text(
                        text = "Sign in once via Xiaomi WebView to link your account and unlock permission token across all tools.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onOpenWebLogin,
                        modifier = Modifier.fillMaxWidth(),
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

        // Theme Picker Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("App Appearance", style = MaterialTheme.typography.titleMedium)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    AppThemeMode.entries.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = themeMode == mode,
                            onClick = { onThemeChange(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index, AppThemeMode.entries.size)
                        ) {
                            Text(mode.name.lowercase().replaceFirstChar { it.uppercase() })
                        }
                    }
                }
            }
        }

        // Default Region Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Default Unlock Data Center", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(DataCenterRegion.AUTO, DataCenterRegion.GLOBAL, DataCenterRegion.INDIA).forEach { reg ->
                        FilterChip(
                            selected = account.region == reg,
                            onClick = { onRegionChange(reg) },
                            label = { Text(reg.displayName) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(DataCenterRegion.EUROPE, DataCenterRegion.RUSSIA, DataCenterRegion.CHINA).forEach { reg ->
                        FilterChip(
                            selected = account.region == reg,
                            onClick = { onRegionChange(reg) },
                            label = { Text(reg.displayName) }
                        )
                    }
                }
            }
        }

        com.maheshtechnicals.mitoolplus.ui.components.UpdateSettingsCard()

        // Diagnostics & Open Source Notices Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Diagnostics & Attributions", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { UniLogger.shareLogFile(settingsContext) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Share Logs")
                    }
                    OutlinedButton(
                        onClick = { showNoticesDialog = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Gavel, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Notices")
                    }
                }
            }
        }

        // About Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.app_logo_mark),
                    contentDescription = "Mi Tool Plus Logo",
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
                Column {
                    Text("Mi Tool Plus v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Native Material 3 Xiaomi & Universal Flasher Suite by Mahesh Technicals (Apache-2.0)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    if (showNoticesDialog) {
        MiAlertDialog(
            onDismissRequest = { showNoticesDialog = false },
            title = { Text("Open Source Notices") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Mi Tool Plus is licensed under the Apache License 2.0.")
                    Text("• Universal Fastboot, FastbootD, PayloadDumper, ADB Sideload & Script Engine: Portions Copyright 2026 sid_imp (Leaf Flasher), Apache-2.0.")
                    Text("• XZ for Java (Tukaani, Public Domain / 0BSD)")
                    Text("• Apache Commons Compress (Apache-2.0)")
                    Text("• Zstd-jni (BSD License)")
                }
            },
            confirmButton = {
                TextButton(onClick = { showNoticesDialog = false }) { Text("Close") }
            }
        )
    }
}
