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
import androidx.compose.runtime.collectAsState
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
    onOpenExtractor: () -> Unit,
    onOpenDownloadHub: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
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
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
                Column {
                    Text(
                        text = "Mi Tool Plus",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Xiaomi Device Suite",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val activeDownloads = com.maheshtechnicals.mitoolplus.core.RomDownloader.tasks
                .collectAsState().value.count { it.isActive }
            Surface(
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(50)).clickable(onClick = onOpenDownloadHub),
                shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Box(contentAlignment = Alignment.Center) {
                    BadgedBox(badge = { if (activeDownloads > 0) Badge { Text("$activeDownloads") } }) {
                        Icon(Icons.Rounded.CloudDownload, contentDescription = "Download Hub", tint = MiOrange, modifier = Modifier.size(22.dp))
                    }
                }
            }
            if (account.isSignedIn) {
                // Only the icon: the name and the (hidden) ID are on the Unlock tab it opens.
                Surface(
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(50)).clickable(onClick = onOpenUnlock),
                    shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.AccountCircle, contentDescription = "Your account", tint = StatusSuccess, modifier = Modifier.size(24.dp))
                    }
                }
            } else {
                Surface(
                    modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onOpenWebLogin),
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Rounded.AccountCircle, contentDescription = null, tint = MiOrange, modifier = Modifier.size(18.dp))
                        Text("Sign In", style = MaterialTheme.typography.labelLarge)
                    }
                }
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
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(onClick = onOpenWebLogin),
                shape = RoundedCornerShape(16.dp),
                color = MiOrange.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, MiOrange.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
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
                            text = "Link your account once to enable unlock & apply tools",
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
            title = "Tools",
            subtitle = "Everything runs natively — no terminal needed"
        )

        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ToolFeatureCard(
                title = "Mi Unlock",
                subtitle = "Retrieve unlock token & unlock bootloader",
                badge = "Fastboot",
                icon = Icons.Rounded.LockOpen,
                accentColor = MiOrange,
                onClick = onOpenUnlock,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
            ToolFeatureCard(
                title = "Mi Flash",
                subtitle = "Flash .tgz, .zip, folder & .img ROMs",
                badge = "ROM",
                icon = Icons.Rounded.FlashOn,
                accentColor = MiCyan,
                onClick = onOpenFlash,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ToolFeatureCard(
                title = "Mi Assistant",
                subtitle = "Sideload official Recovery ROMs (Locked BL)",
                badge = "No Unlock",
                icon = Icons.Rounded.SystemUpdate,
                accentColor = StatusSuccess,
                onClick = onOpenAssistant,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
            ToolFeatureCard(
                title = "Mi Apply",
                subtitle = "HyperOS Community unlock permission timer",
                badge = "00:00 CST",
                icon = Icons.Rounded.VerifiedUser,
                accentColor = StatusWarning,
                onClick = onOpenCommunity,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }

        ToolFeatureCard(
            title = "Remote Firmware Extractor",
            subtitle = "Pull boot, init_boot or vbmeta straight from a ROM .zip URL",
            badge = "FCE Tool",
            icon = Icons.Rounded.CloudDownload,
            accentColor = Color(0xFFA855F7),
            onClick = onOpenExtractor,
            modifier = Modifier.fillMaxWidth()
        )

        ToolFeatureCard(
            title = "Universal Flasher",
            subtitle = "FastbootD ROM wizard, partition flasher, payload.bin extractor, ADB sideload & terminal",
            badge = "Any Android",
            icon = Icons.Rounded.DeveloperBoard,
            accentColor = MiCyan,
            onClick = onOpenUniversal,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(12.dp))
    }
}
