package com.maheshtechnicals.mitoolplus.universal.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.StatusBanner
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import com.maheshtechnicals.mitoolplus.universal.service.FlashForegroundService
import com.maheshtechnicals.mitoolplus.universal.vm.UniversalViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UniversalHostScreen(
    onOpenMiAssistant: () -> Unit,
    onMessage: (String) -> Unit,
    universalViewModel: UniversalViewModel = viewModel()
) {
    val context = LocalContext.current
    val fastbootMode by universalViewModel.fastbootMode.collectAsState()
    val deviceInfo by universalViewModel.deviceInfo.collectAsState()
    val adbDevice by universalViewModel.adbDevice.collectAsState()
    val adbAwaitingAuth by universalViewModel.adbAwaitingAuth.collectAsState()
    val isGlobalBusy by universalViewModel.isGlobalBusy.collectAsState()
    val busyReason by universalViewModel.globalBusyReason.collectAsState()
    val workspaceBanner by universalViewModel.workspaceBanner.collectAsState()
    val isFlashingActive by universalViewModel.isFlashingActive.collectAsState()
    val isSingleFlashing by universalViewModel.isSinglePartitionFlashing.collectAsState()
    val isSideloading by universalViewModel.isSideloading.collectAsState()
    val execProgress by universalViewModel.executionProgress.collectAsState()
    val singleProgress by universalViewModel.singlePartitionProgressPercent.collectAsState()
    val sideloadProgress by universalViewModel.sideloadProgress.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var helpTopic by remember { mutableStateOf<UniversalHelpTopic?>(null) }
    var showGuideDialog by remember { mutableStateOf(false) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    // Surface interrupted-flash recovery warning if process died mid-flash previously
    LaunchedEffect(Unit) {
        val prevOp = FlashForegroundService.consumeInterruptedLabel(context)
        if (!prevOp.isNullOrBlank()) {
            universalViewModel.showWorkspaceBanner(
                isSuccess = false,
                text = "Previous operation '$prevOp' was interrupted before completion. Check slot/partition health before rebooting."
            )
        }
    }

    // Listen for Cancel button inside ForegroundService notification
    LaunchedEffect(universalViewModel) {
        FlashForegroundService.cancelRequests.collect {
            universalViewModel.cancelExecution()
            universalViewModel.cancelAdbSideload()
            universalViewModel.cancelSelectiveZipExtraction()
        }
    }

    // Sync active transfer state with FlashForegroundService
    val anyActiveTransfer = isFlashingActive || isSingleFlashing || isSideloading
    LaunchedEffect(
        anyActiveTransfer,
        execProgress.overallPercent,
        singleProgress,
        sideloadProgress.percent,
        busyReason
    ) {
        if (anyActiveTransfer) {
            val pct = when {
                isFlashingActive -> execProgress.overallPercent
                isSingleFlashing -> singleProgress
                isSideloading -> sideloadProgress.percent
                else -> -1
            }
            val title = busyReason ?: "USB Operation Running"
            val detail = when {
                isFlashingActive -> execProgress.currentTaskName.ifBlank { "Step ${execProgress.currentStep}/${execProgress.totalSteps}" }
                isSideloading -> sideloadProgress.statusMessage
                else -> "Do not unplug the USB cable"
            }
            FlashForegroundService.update(context, title, detail, pct)
        } else {
            FlashForegroundService.stop(context)
        }
    }

    val startForegroundServiceSafely: (String) -> Unit = { title ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        FlashForegroundService.start(context, title, "Do not unplug the USB cable", 0)
    }

    val tabTitles = listOf("Flasher", "Partition", "Sideload", "Tools")

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    SectionHeader(
                        title = "Universal Flasher",
                        subtitle = "Any Android fastboot / FastbootD / ADB Sideload"
                    )
                }
                IconButton(onClick = { showGuideDialog = true }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                        contentDescription = "Quick Guide",
                        tint = MiCyan
                    )
                }
            }

            UniversalDeviceStatusCard(
                fastbootMode = fastbootMode,
                deviceInfo = deviceInfo,
                adbLabel = adbDevice?.productName,
                adbAwaitingAuth = adbAwaitingAuth,
                isBusy = isGlobalBusy,
                onScanUsb = universalViewModel::scanDevices
            )

            workspaceBanner.takeIf { it.visible && it.text.isNotBlank() }?.let { banner ->
                StatusBanner(
                    message = banner.text,
                    isError = !banner.isSuccess,
                    isSuccess = banner.isSuccess
                )
            }
        }

        PrimaryTabRow(selectedTabIndex = selectedTab) {
            tabTitles.forEachIndexed { idx, label ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    text = { Text(label, maxLines = 1) }
                )
            }
        }

        when (selectedTab) {
            0 -> FlasherTab(
                viewModel = universalViewModel,
                onShowHelp = { helpTopic = it },
                onMessage = onMessage,
                onStartServiceNotice = startForegroundServiceSafely,
                modifier = Modifier.weight(1f)
            )

            1 -> PartitionTab(
                viewModel = universalViewModel,
                onShowHelp = { helpTopic = it },
                onMessage = onMessage,
                onStartServiceNotice = startForegroundServiceSafely,
                modifier = Modifier.weight(1f)
            )

            2 -> SideloadTab(
                viewModel = universalViewModel,
                onShowHelp = { helpTopic = it },
                onOpenMiAssistant = onOpenMiAssistant,
                onMessage = onMessage,
                onStartServiceNotice = startForegroundServiceSafely,
                modifier = Modifier.weight(1f)
            )

            else -> ToolsTab(
                viewModel = universalViewModel,
                onShowHelp = { helpTopic = it },
                onMessage = onMessage,
                modifier = Modifier.weight(1f)
            )
        }
    }

    FeatureHelpDialog(
        topic = helpTopic,
        onDismiss = { helpTopic = null }
    )

    if (showGuideDialog) {
        AlertDialog(
            onDismissRequest = { showGuideDialog = false },
            icon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = MiCyan) },
            title = { Text("Universal Flasher Guide") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("• Flasher: Load any ROM .zip, .tgz, or unpacked folder with .bat/.sh script, customize A/B slots, overrides & VBMeta.")
                    Text("• Partition: Flash single .img partitions directly (including boot, init_boot, recovery, vbmeta, super) or extract them from ROM ZIP / payload.bin.")
                    Text("• Sideload: Stream recovery ZIP packages via USB ADB Sideload to TWRP, OrangeFox, or AOSP recoveries.")
                    Text("• Tools: Custom fastboot/adb commands, reboot controls, active A/B slot switch, Format Data, and diagnostic log capture.")
                }
            },
            confirmButton = {
                TextButton(onClick = { showGuideDialog = false }) { Text("Got it") }
            }
        )
    }
}
