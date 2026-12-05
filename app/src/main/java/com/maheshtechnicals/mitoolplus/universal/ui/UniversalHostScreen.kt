package com.maheshtechnicals.mitoolplus.universal.ui

import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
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
    val isGrabbingLogs by universalViewModel.isGrabbingLogs.collectAsState()
    val execProgress by universalViewModel.executionProgress.collectAsState()
    val singleProgress by universalViewModel.singlePartitionProgressPercent.collectAsState()
    val sideloadProgress by universalViewModel.sideloadProgress.collectAsState()
    val grabLogsPercent by universalViewModel.grabLogsProgressPercent.collectAsState()
    val grabLogsStatus by universalViewModel.grabLogsStatusText.collectAsState()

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
    val anyActiveTransfer = isFlashingActive || isSingleFlashing || isSideloading || isGrabbingLogs
    LaunchedEffect(
        anyActiveTransfer,
        execProgress.overallPercent,
        singleProgress,
        sideloadProgress.percent,
        grabLogsPercent,
        grabLogsStatus,
        busyReason
    ) {
        if (anyActiveTransfer) {
            val pct = when {
                isFlashingActive -> execProgress.overallPercent
                isSingleFlashing -> singleProgress
                isSideloading -> sideloadProgress.percent
                isGrabbingLogs -> grabLogsPercent
                else -> -1
            }
            val title = busyReason ?: "USB Operation Running"
            val detail = when {
                isFlashingActive -> execProgress.currentTaskName.ifBlank { "Step ${execProgress.currentStep}/${execProgress.totalSteps}" }
                isSideloading -> sideloadProgress.statusMessage
                isGrabbingLogs -> grabLogsStatus.ifBlank { "Collecting diagnostic logs..." }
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

        PrimaryTabRow(
            selectedTabIndex = selectedTab,
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.primary
        ) {
            tabTitles.forEachIndexed { idx, label ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    selectedContentColor = MaterialTheme.colorScheme.primary,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    text = { Text(label, maxLines = 1, style = MaterialTheme.typography.labelLarge) }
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
                onStartServiceNotice = startForegroundServiceSafely,
                modifier = Modifier.weight(1f)
            )
        }
    }

    FeatureHelpDialog(
        topic = helpTopic,
        onDismiss = { helpTopic = null }
    )

    if (showGuideDialog) {
        var guideStep by remember { mutableIntStateOf(0) }
        val steps = listOf(
            "1. ROM Flasher (Bootloader & FastbootD)" to
                "Load any Fastboot .zip, OTA payload.bin .zip, .tgz, unpacked folder, or loose .img files. Configure A/B slots, Wipe Data, custom .img overrides (root boot/init_boot), and VBMeta verity before flashing.",
            "2. Single Partition & ZIP/Payload Extractor" to
                "Inspect multi-GB ROM ZIPs or payload.bin archives without unpacking the whole ROM, extract boot/init_boot/vbmeta directly to storage, and flash individual partitions with automatic sparse chunking.",
            "3. Universal ADB Sideload" to
                "Stream GApps, Magisk, KernelSU, AnyKernel3, or custom recovery OTA ZIPs via ADB Sideload (with RSA key authorization). For locked Xiaomi Stock Recovery, use the dedicated Mi Assistant tool.",
            "4. Device Tools & Supported Modes" to
                "Run custom Fastboot/ADB commands with file attachments, reboot across System / Bootloader / FastbootD / Recovery, switch A/B slots, Format Data, and capture full diagnostic log ZIPs.\n\nNote: Samsung Odin/Download Mode, Qualcomm EDL (9008), and MediaTek BROM are NOT supported."
        )
        val (stepTitle, stepBody) = steps[guideStep]
        MiAlertDialog(
            onDismissRequest = { showGuideDialog = false },
            icon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = MiCyan) },
            title = { Text(stepTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Tutor Step ${guideStep + 1} of ${steps.size}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MiCyan
                    )
                    Text(stepBody, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                if (guideStep < steps.lastIndex) {
                    TextButton(onClick = { guideStep++ }) { Text("Next") }
                } else {
                    TextButton(onClick = { showGuideDialog = false }) { Text("Done") }
                }
            },
            dismissButton = {
                if (guideStep > 0) {
                    TextButton(onClick = { guideStep-- }) { Text("Back") }
                } else {
                    TextButton(onClick = { showGuideDialog = false }) { Text("Close") }
                }
            }
        )
    }
}
