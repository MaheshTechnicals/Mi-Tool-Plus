package com.maheshtechnicals.mitoolplus.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.maheshtechnicals.mitoolplus.R
import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.ui.components.DeviceStatusHeroCard
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.ToolFeatureCard
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning

@Composable
fun DashboardScreen(
    device: ConnectedDevice,
    account: MiAccountSession,
    onScanUsb: () -> Unit,
    onRebootSystem: () -> Unit,
    onRebootFastboot: () -> Unit,
    onOpenWebLogin: () -> Unit,
    onOpenUnlock: () -> Unit,
    onOpenFlash: () -> Unit,
    onOpenUniversal: () -> Unit,
    onOpenAssistant: () -> Unit,
    onOpenCommunity: () -> Unit,
    onOpenExtractor: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Header with Brand & Account Pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.app_logo_mark),
                    contentDescription = "Mi Tool Plus Logo",
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(13.dp))
                )
                Column {
                    Text(
                        text = "Mi Tool Plus",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Xiaomi Device Suite",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = { if (account.isSignedIn) onOpenUnlock() else onOpenWebLogin() }),
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AccountCircle,
                        contentDescription = null,
                        tint = if (account.isSignedIn) StatusSuccess else MiOrange,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (account.isSignedIn) account.displayName.take(14) else "Sign In",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }

        // Live USB OTG Hero Card
        DeviceStatusHeroCard(
            device = device,
            onScanClick = onScanUsb,
            onRebootSystem = onRebootSystem,
            onRebootFastboot = onRebootFastboot
        )

        if (!account.isSignedIn) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(onClick = onOpenWebLogin),
                shape = RoundedCornerShape(20.dp),
                color = MiOrange.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, MiOrange.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Login,
                        contentDescription = null,
                        tint = MiOrange
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Sign in with Xiaomi Account",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "One-time WebView login auto-links unlock permission token across Mi Tool Plus",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = MiOrange)
                }
            }
        }

        // Core Tools Bento Grid
        SectionHeader(
            title = "Core Utilities",
            subtitle = "Full native GUI — no terminal commands required"
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ToolFeatureCard(
                title = "Mi Unlock",
                subtitle = "Retrieve unlock token & unlock bootloader",
                badge = "Fastboot",
                icon = Icons.Rounded.LockOpen,
                accentColor = MiOrange,
                onClick = onOpenUnlock,
                modifier = Modifier.weight(1f)
            )
            ToolFeatureCard(
                title = "Mi Flash",
                subtitle = "Flash .tgz, .zip, folder & .img ROMs",
                badge = "ROM",
                icon = Icons.Rounded.FlashOn,
                accentColor = MiCyan,
                onClick = onOpenFlash,
                modifier = Modifier.weight(1f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ToolFeatureCard(
                title = "Mi Assistant",
                subtitle = "Sideload official Recovery ROMs (Locked BL)",
                badge = "No Unlock",
                icon = Icons.Rounded.SystemUpdate,
                accentColor = StatusSuccess,
                onClick = onOpenAssistant,
                modifier = Modifier.weight(1f)
            )
            ToolFeatureCard(
                title = "Mi Apply",
                subtitle = "HyperOS Community unlock permission timer",
                badge = "00:00 CST",
                icon = Icons.Rounded.VerifiedUser,
                accentColor = StatusWarning,
                onClick = onOpenCommunity,
                modifier = Modifier.weight(1f)
            )
        }

        ToolFeatureCard(
            title = "Remote Firmware Extractor",
            subtitle = "Extract boot.img, init_boot.img, or vbmeta directly from remote ROM .zip URLs via HTTP Range",
            badge = "FCE Tool",
            icon = Icons.Rounded.CloudDownload,
            accentColor = Color(0xFFA855F7),
            onClick = onOpenExtractor
        )

        ToolFeatureCard(
            title = "Universal Flasher",
            subtitle = "Multi-brand FastbootD ROM wizard, single partition flasher, payload.bin extractor, ADB sideload & device terminal",
            badge = "Any Android",
            icon = Icons.Rounded.DeveloperBoard,
            accentColor = MiCyan,
            onClick = onOpenUniversal
        )

        Spacer(Modifier.height(12.dp))
    }
}
