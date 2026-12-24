package com.maheshtechnicals.mitoolplus.universal.ui

import androidx.compose.ui.platform.LocalConfiguration
import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maheshtechnicals.mitoolplus.ui.components.DeviceMetaPill
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import com.maheshtechnicals.mitoolplus.universal.fastboot.DeviceInfo
import com.maheshtechnicals.mitoolplus.universal.fastboot.FastbootMode
import com.maheshtechnicals.mitoolplus.universal.script.ExecutionProgress
import com.maheshtechnicals.mitoolplus.universal.script.FlashExecutionState
import com.maheshtechnicals.mitoolplus.universal.script.ZipExtractionProgress
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

@Composable
fun UniversalDeviceStatusCard(
    fastbootMode: FastbootMode,
    deviceInfo: DeviceInfo?,
    adbLabel: String?,
    adbAwaitingAuth: Boolean,
    isBusy: Boolean,
    onScanUsb: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (modeTitle, accent, icon) = when {
        adbAwaitingAuth -> Triple("ADB Authorization Needed", StatusWarning, Icons.Rounded.Security)
        fastbootMode == FastbootMode.FASTBOOTD -> Triple("FastbootD (Userspace)", MiCyan, Icons.Rounded.DeveloperBoard)
        fastbootMode == FastbootMode.BOOTLOADER -> Triple("Fastboot Bootloader", StatusSuccess, Icons.Rounded.Usb)
        fastbootMode == FastbootMode.ADB_SIDELOAD -> Triple("ADB Sideload Mode", StatusSuccess, Icons.Rounded.SystemUpdate)
        fastbootMode == FastbootMode.ADB || fastbootMode == FastbootMode.ADB_RECOVERY ->
            Triple("ADB Connected", MiCyan, Icons.Rounded.PhonelinkSetup)
        fastbootMode == FastbootMode.RECONNECTING -> Triple("Reconnecting USB...", StatusWarning, Icons.Rounded.Sync)
        else -> Triple("No Device Detected", MaterialTheme.colorScheme.onSurfaceVariant, Icons.Rounded.UsbOff)
    }

    val headline = when {
        fastbootMode.isBootloaderOrFastbootd && deviceInfo != null && deviceInfo.productName.isNotBlank() ->
            deviceInfo.productName
        !adbLabel.isNullOrBlank() -> adbLabel
        else -> modeTitle
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (fastbootMode != FastbootMode.DISCONNECTED) accent.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = headline,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                adbAwaitingAuth -> "Accept RSA USB Debugging prompt on target phone"
                                fastbootMode == FastbootMode.DISCONNECTED -> "Connect a device via USB OTG"
                                fastbootMode == FastbootMode.RECONNECTING -> "Keep the cable attached"
                                headline == modeTitle -> "Reading device information..."
                                else -> modeTitle
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (fastbootMode != FastbootMode.DISCONNECTED || adbAwaitingAuth) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2
                        )
                    }
                }

                FilledTonalButton(
                    onClick = onScanUsb,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Scan")
                }
            }

            if (deviceInfo != null && fastbootMode.isBootloaderOrFastbootd) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DeviceMetaPill("Mode", if (fastbootMode == FastbootMode.FASTBOOTD) "FastbootD" else "Bootloader")
                    if (deviceInfo.currentSlot.isNotBlank() && !deviceInfo.currentSlot.equals("unknown", true)) {
                        DeviceMetaPill("Slot", deviceInfo.currentSlot.uppercase(Locale.US))
                    }
                    if (deviceInfo.bootloaderVersion.isNotBlank() && !deviceInfo.bootloaderVersion.equals("Unknown", true)) {
                        DeviceMetaPill("BL", deviceInfo.bootloaderVersion)
                    }
                }
            }
        }
    }
}

@Composable
fun UniversalProgressCard(
    progressFlow: StateFlow<ExecutionProgress>,
    zipProgressFlow: StateFlow<ZipExtractionProgress>? = null,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress by progressFlow.collectAsState()
    val zipProgState = zipProgressFlow?.collectAsState()
    val animatedStep by animateFloatAsState(
        targetValue = (progress.stepPercent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(140),
        label = "universalStepProgress"
    )
    val animatedOverall by animateFloatAsState(
        targetValue = (progress.overallPercent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(140),
        label = "universalOverallProgress"
    )

    val pausePending = progress.pauseRequested && progress.state != FlashExecutionState.PAUSED
    val statusColor = if (pausePending) StatusWarning else when (progress.state) {
        FlashExecutionState.COMPLETED -> StatusSuccess
        FlashExecutionState.FAILED -> StatusDanger
        FlashExecutionState.PAUSED, FlashExecutionState.CANCELLED, FlashExecutionState.WAITING_FOR_RECONNECT -> StatusWarning
        FlashExecutionState.RUNNING -> MiOrange
        FlashExecutionState.IDLE -> MiCyan
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = when (progress.state) {
                        FlashExecutionState.FAILED -> "Failed at step ${progress.currentStep} of ${progress.totalSteps}"
                        FlashExecutionState.CANCELLED -> "Cancelled at step ${progress.currentStep} of ${progress.totalSteps}"
                        FlashExecutionState.COMPLETED -> "Completed"
                        FlashExecutionState.PAUSED -> "Paused at step ${progress.currentStep} of ${progress.totalSteps}"
                        FlashExecutionState.WAITING_FOR_RECONNECT -> "Waiting for the phone to reconnect"
                        // The image in flight is still being written: not "Paused" yet, so nobody unplugs (G-18).
                        else -> if (pausePending) "Pausing after step ${progress.currentStep}" else if (progress.totalSteps > 0) "Step ${progress.currentStep} of ${progress.totalSteps}" else "Ready"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = statusColor
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (progress.transferSpeedMbPerSec > 0.0) {
                        Text(
                            text = String.format(Locale.US, "%.1f MB/s", progress.transferSpeedMbPerSec),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelLarge,
                            color = StatusSuccess
                        )
                    }
                    Text(
                        text = "${progress.overallPercent}%",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            val taskLabel = progress.currentTaskName.ifBlank { progress.statusMessage }
            if (taskLabel.isNotBlank()) {
                Text(
                    text = taskLabel,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // "Waiting for device (12s)", "Wiping super...": shown under the step it belongs to (G-18).
            val status = progress.statusMessage
            if (progress.currentTaskName.isNotBlank() && !status.startsWith(progress.currentTaskName)) {
                Text(status, style = MaterialTheme.typography.bodySmall, color = statusColor, maxLines = 2)
            }

            LinearProgressIndicator(
                progress = { animatedOverall },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = statusColor,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )

            if (progress.totalSteps > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Current image",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "${progress.stepPercent}%",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                LinearProgressIndicator(
                    progress = { animatedStep },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = MiCyan,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }

            val zipProg = zipProgState?.value
            if (zipProg != null && zipProg.isExtracting) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val activeNames = zipProg.activeWorkers.joinToString(", ") { "${it.partitionName} (${it.percent}%)" }
                        Text(
                            text = if (activeNames.isNotBlank()) "Extracting: $activeNames" else zipProg.currentFile,
                            style = MaterialTheme.typography.labelSmall,
                            color = MiCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        LinearProgressIndicator(
                            progress = { (zipProg.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            color = MiCyan,
                            trackColor = MaterialTheme.colorScheme.surface
                        )
                    }
                }
            }

            if (progress.state == FlashExecutionState.RUNNING ||
                progress.state == FlashExecutionState.PAUSED ||
                progress.state == FlashExecutionState.WAITING_FOR_RECONNECT
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!progress.pauseRequested) {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Pause")
                        }
                    } else {
                        Button(
                            onClick = onResume,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = StatusSuccess)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Resume")
                        }
                    }

                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDanger),
                        border = BorderStroke(1.dp, StatusDanger.copy(alpha = 0.6f))
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Cancel")
                    }
                }
            }
        }
    }
}

/** Landscape, split screen or very large text: fixed headers and footers no longer fit beside a list (audit E9/E10). */
@Composable
internal fun isCrampedWindow(): Boolean {
    val configuration = LocalConfiguration.current
    return configuration.screenHeightDp < 500 || configuration.fontScale > 1.3f
}

private val LOG_FAILURE = Regex("""\bFAIL(ED)?\b""", RegexOption.IGNORE_CASE)
private val LOG_SUCCESS = Regex("""\bCOMPLETED?\b""", RegexOption.IGNORE_CASE)

@Composable
fun UniversalConsoleCard(
    logsFlow: StateFlow<List<String>>,
    isExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    onClearLogs: () -> Unit,
    onShareLog: () -> Unit,
    onMessage: (String) -> Unit = {},
    consoleHeight: Dp = 210.dp,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val logs by logsFlow.collectAsState()
    val listState = rememberLazyListState()
    val chevronRotation by animateFloatAsState(
        targetValue = if (isExpanded) 180f else 0f,
        animationSpec = tween(180),
        label = "consoleChevron"
    )

    // Keyed on the last line too: once the buffer is full its size stops changing (audit E18).
    LaunchedEffect(logs.size, logs.lastOrNull(), isExpanded) {
        if (isExpanded && logs.isNotEmpty()) {
            listState.scrollToItem(logs.lastIndex)
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onToggleExpanded,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = MiCyan,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Execution Log (${logs.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier
                            .size(18.dp)
                            .rotate(chevronRotation),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    IconButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(
                                ClipData.newPlainText("Mi Tool Plus Log", com.maheshtechnicals.mitoolplus.universal.util.LogRedactor.redactAll(logs).joinToString("\n")).apply {
                                    // Android 13+ shows a copy preview; mark it sensitive so the log text is hidden there (audit E8).
                                    description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                                }
                            )
                            onMessage("Log copied to clipboard")
                        },
                        enabled = logs.isNotEmpty()
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy log", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onShareLog, enabled = logs.isNotEmpty()) {
                        Icon(Icons.Rounded.Share, contentDescription = "Share log", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onClearLogs, enabled = logs.isNotEmpty()) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Clear log", modifier = Modifier.size(18.dp))
                    }
                }
            }

            AnimatedVisibility(visible = isExpanded) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .height(consoleHeight),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                ) {
                    if (logs.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Waiting for USB activity...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            itemsIndexed(logs) { _, line ->
                                val color = when {
                                    line.startsWith("✗") || line.contains("[ERROR]", true) || LOG_FAILURE.containsMatchIn(line) -> StatusDanger
                                    line.contains("[WARN]", true) || line.contains("SKIPPED", true) -> StatusWarning
                                    line.startsWith("✓") || line.contains("[OK]", true) || LOG_SUCCESS.containsMatchIn(line) -> StatusSuccess
                                    line.contains("[CMD]", true) || line.contains(">>>") -> MiCyan
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                Text(
                                    text = line,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp,
                                    lineHeight = 15.sp,
                                    color = color
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SlotSegmentedToggle(
    selectedSlot: String,
    onSlotSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    options: List<String> = listOf("a", "b", "both")
) {
    val labels = mapOf("a" to "Slot A", "b" to "Slot B", "both" to "A + B")
    SingleChoiceSegmentedButtonRow(modifier = modifier.fillMaxWidth()) {
        options.forEachIndexed { index, slotKey ->
            SegmentedButton(
                selected = selectedSlot.equals(slotKey, ignoreCase = true),
                onClick = { onSlotSelected(slotKey) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size)
            ) {
                Text(labels[slotKey] ?: slotKey, maxLines = 1)
            }
        }
    }
}

enum class UniversalHelpTopic(
    val title: String,
    val whatItDoes: String,
    val whenToUse: String,
    val tip: String,
    val icon: ImageVector,
    val isCaution: Boolean = false
) {
    BOOT_SLOT(
        title = "Target Slot & Post-Flash Reboot",
        whatItDoes = "Phones with A/B seamless updates maintain two system slots (A and B). Scripts can target Slot A, Slot B, or Both Slots.",
        whenToUse = "Select the inactive or recommended slot, or leave 'Both (A+B)' if your ROM guide tells you to populate both slots.",
        tip = "Normal ROM installs should restart directly to Android System after completion.",
        icon = Icons.Rounded.Layers
    ),
    WIPE_DATA(
        title = "Wipe Userdata (Clean Flash)",
        whatItDoes = "Formats userdata and metadata partitions, erasing all installed apps, accounts, and internal storage files.",
        whenToUse = "Choose Clean Flash when switching ROM families or upgrading major Android versions; choose Dirty Flash to keep data on minor updates.",
        tip = "Back up your personal data before enabling Wipe Data.",
        icon = Icons.Rounded.DeleteSweep,
        isCaution = true
    ),
    CUSTOM_PARTITIONS(
        title = "Custom Partition Overrides",
        whatItDoes = "Injects or replaces individual .img files (e.g. boot, init_boot, super_empty, recovery) in the ROM package before flashing.",
        whenToUse = "Use when you want to flash a pre-patched root boot/init_boot image or replace stock recovery together with the ROM.",
        tip = "Tap any added file's chip to remap its target partition name.",
        icon = Icons.AutoMirrored.Rounded.NoteAdd
    ),
    VBMETA_VERITY(
        title = "Disable VBMeta Verification",
        whatItDoes = "Appends --disable-verity --disable-verification when flashing vbmeta images.",
        whenToUse = "Required for many GSIs and custom/port ROMs whose system or vendor images are unsigned.",
        tip = "For untouched official stock ROMs, keeping verification enabled is usually safe.",
        icon = Icons.Rounded.VerifiedUser,
        isCaution = true
    ),
    SINGLE_PARTITION(
        title = "Single Partition Flash",
        whatItDoes = "Flashes one .img file directly to boot, init_boot, recovery, dtbo, vbmeta, or super. Large raw images automatically stream in sparse/chunked blocks.",
        whenToUse = "Fast way to install custom recoveries, patched boot images for root, or unbrick an individual partition.",
        tip = "Logical partitions (system, vendor, product) require FastbootD mode.",
        icon = Icons.Rounded.SdStorage
    ),
    ZIP_EXTRACT(
        title = "Selective Partition Extractor",
        whatItDoes = "Inspects ROM ZIPs and OTA payload.bin archives directly on-device and extracts only the partition .img files you choose.",
        whenToUse = "Need only boot.img or init_boot.img without unpacking a 6 GB ROM archive.",
        tip = "Use the Root Preset button to select boot & init_boot in one tap.",
        icon = Icons.Rounded.Unarchive
    ),
    ADB_SIDELOAD(
        title = "Universal ADB Sideload",
        whatItDoes = "Streams flashable recovery ZIPs over USB ADB protocol to custom recoveries (TWRP, OrangeFox, LineageOS, AOSP Recovery).",
        whenToUse = "Enter ADB Sideload mode on your recovery, select a recovery ZIP, and start streaming.",
        tip = "Locked Xiaomi Stock Recovery requires the dedicated Mi Assistant tool instead.",
        icon = Icons.Rounded.SystemUpdate
    ),
    COMMAND_RUNNER(
        title = "Custom Fastboot / ADB Runner",
        whatItDoes = "Runs single Fastboot or ADB commands directly over the native USB connection without requiring PC binaries.",
        whenToUse = "Inspect getvar variables, erase misc/cache, or flash a file attached via 'Attach File'.",
        tip = "Prefix with 'fastboot ' or 'adb ', or attach an .img file and reference its placeholder filename.",
        icon = Icons.Rounded.Terminal
    ),
    GRAB_LOGS(
        title = "Device Diagnostic Capture",
        whatItDoes = "Collects device state (getvar all / ADB dumpsys / logcat / kernel logs) and Mi Tool Plus USB session logs into one shareable bundle.",
        whenToUse = "Share diagnostics when troubleshooting bootloops or USB compatibility issues.",
        tip = "Sensitive Mi Account session tokens are automatically kept out of universal USB logs.",
        icon = Icons.Rounded.BugReport
    ),
    FORMAT_DATA(
        title = "Format Userdata",
        whatItDoes = "Executes fastboot format/erase userdata, wiping all user files and encryption keys.",
        whenToUse = "When switching ROMs across encrypted builds or resolving data corruption.",
        tip = "Always irreversible — double confirmation is required.",
        icon = Icons.Rounded.DeleteForever,
        isCaution = true
    )
}

@Composable
fun FeatureHelpIconButton(
    topic: UniversalHelpTopic,
    onSelectTopic: (UniversalHelpTopic) -> Unit
) {
    IconButton(onClick = { onSelectTopic(topic) }) {
        Icon(
            imageVector = Icons.Rounded.Info,
            contentDescription = "Info: ${topic.title}",
            tint = if (topic.isCaution) StatusWarning else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
fun FeatureHelpDialog(
    topic: UniversalHelpTopic?,
    onDismiss: () -> Unit
) {
    if (topic == null) return
    MiAlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = topic.icon,
                contentDescription = null,
                tint = if (topic.isCaution) StatusWarning else MiCyan
            )
        },
        title = { Text(topic.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = topic.whatItDoes,
                    style = MaterialTheme.typography.bodyMedium
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("When to use", style = MaterialTheme.typography.labelLarge, color = MiCyan)
                        Text(topic.whenToUse, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = (if (topic.isCaution) StatusWarning else StatusSuccess).copy(alpha = 0.12f)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = if (topic.isCaution) "Caution" else "Tip",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (topic.isCaution) StatusWarning else StatusSuccess
                        )
                        Text(topic.tip, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Got it") }
        }
    )
}
