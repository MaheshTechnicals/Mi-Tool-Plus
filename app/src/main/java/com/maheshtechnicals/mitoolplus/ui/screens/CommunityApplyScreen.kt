package com.maheshtechnicals.mitoolplus.ui.screens

import com.maheshtechnicals.mitoolplus.ui.components.MiAlertDialog
import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.ScheduleSend
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.core.timing.BurstEngine
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogEntry
import com.maheshtechnicals.mitoolplus.data.model.ApplyRunState
import com.maheshtechnicals.mitoolplus.data.model.CommunityApplyState
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import com.maheshtechnicals.mitoolplus.ui.components.AccountApplyStatusChip
import com.maheshtechnicals.mitoolplus.ui.components.ApplyHistoryBottomSheet
import com.maheshtechnicals.mitoolplus.ui.components.ApplyResultBottomSheet
import com.maheshtechnicals.mitoolplus.ui.components.CompactTogglePill
import com.maheshtechnicals.mitoolplus.ui.components.CustomTimingsBottomSheet
import com.maheshtechnicals.mitoolplus.ui.components.ExecutionLogCard
import com.maheshtechnicals.mitoolplus.ui.components.FullscreenLogDialog
import com.maheshtechnicals.mitoolplus.ui.components.LatencyBarsBadge
import com.maheshtechnicals.mitoolplus.ui.components.SectionHeader
import com.maheshtechnicals.mitoolplus.ui.components.TelemetryProgressBar
import com.maheshtechnicals.mitoolplus.ui.components.TriggerChip
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import com.maheshtechnicals.mitoolplus.core.timing.TriggerPlanner
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun CommunityApplyScreen(
    state: CommunityApplyState,
    account: MiAccountSession,
    currentBeijingMsProvider: () -> Long,
    onOpenWebLogin: () -> Unit,
    onCookieChange: (String) -> Unit,
    onRevealPress: () -> Unit,
    onRevealRelease: () -> Unit,
    onClearToken: () -> Unit,
    onCheckStatus: () -> Unit,
    onSyncNtp: () -> Unit,
    onConfirmDeviceClockFallback: () -> Unit,
    onMeasureLatency: () -> Unit,
    onProfileSelect: (TimingProfile) -> Unit,
    onCustomTimingsSave: (List<Int>) -> Unit,
    onNtpServerSelect: (NtpServerOption) -> Unit,
    onBurstCountChange: (Int) -> Unit,
    onBurstIntervalChange: (Int) -> Unit,
    onToggle12Hour: (Boolean) -> Unit,
    onToggleMillis: (Boolean) -> Unit,
    onToggleKeepScreenOn: (Boolean) -> Unit,
    onSubmitNow: () -> Unit,
    onArmBurst: (Boolean) -> Unit,
    onCancelRun: () -> Unit,
    onDismissResult: () -> Unit,
    onStartUnlockWait: (Int) -> Unit,
    onClearUnlockWait: () -> Unit,
    onDeleteHistoryRun: (Long) -> Unit,
    onCopyLogs: () -> String,
    onClearLogs: () -> Unit,
    onShowMessage: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var beijingNowMs by remember { mutableLongStateOf(currentBeijingMsProvider()) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showCustomTimingsSheet by remember { mutableStateOf(false) }
    var showFullscreenLog by remember { mutableStateOf(false) }
    var showConfigPage by remember { mutableStateOf(false) }
    var bindWaitEndMs by remember { mutableLongStateOf(0L) }
    var localNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val settings = state.applySettings
    val showMillis = settings.showMilliseconds
    val use12Hour = settings.use12HourClock
    val isArmedOrRunning = state.runState.isActive

    // The armed notification (with its Cancel button) needs the Android 13+ permission; arm whatever the answer is.
    var pendingArmTomorrow by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingArmTomorrow?.let(onArmBurst)
        pendingArmTomorrow = null
    }
    val arm: (Boolean) -> Unit = { forceTomorrow ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingArmTomorrow = forceTomorrow
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onArmBurst(forceTomorrow)
        }
    }

    // Auto-sync Beijing NTP clock once when entering screen if not synced yet
    LaunchedEffect(Unit) {
        if (state.ntpSync == null && !state.isSyncingNtp) {
            onSyncNtp()
        }
    }

    // Tick clock smoothly in milliseconds or 1s cadence
    LaunchedEffect(showMillis) {
        while (isActive) {
            if (showMillis) {
                withFrameNanos { beijingNowMs = currentBeijingMsProvider() }
            } else {
                val now = currentBeijingMsProvider()
                beijingNowMs = now
                delay(1_000L - (now % 1_000L) + 5L)
            }
        }
    }

    LaunchedEffect(bindWaitEndMs, settings.unlockWaitEndMs) {
        while (isActive) {
            localNowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    // Apply FLAG_SECURE when token is revealed
    DisposableEffect(state.revealedToken) {
        val window = (context as? Activity)?.window
        if (state.revealedToken != null) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // The view flag, not the window flag: MainActivity owns that one while a USB operation runs.
    val view = LocalView.current
    DisposableEffect(isArmedOrRunning, settings.keepScreenOn) {
        view.keepScreenOn = isArmedOrRunning && settings.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    val spinInf = rememberInfiniteTransition(label = "ntpSpin")
    val spinAngle by spinInf.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "spin"
    )

    BackHandler(enabled = showConfigPage) { showConfigPage = false }
    if (showConfigPage) {
        ApplyConfigPage(
            settings = settings,
            onProfileSelect = onProfileSelect,
            onNtpServerSelect = onNtpServerSelect,
            onBurstCountChange = onBurstCountChange,
            onBurstIntervalChange = onBurstIntervalChange,
            onToggleKeepScreenOn = onToggleKeepScreenOn,
            onToggle12Hour = onToggle12Hour,
            onToggleMillis = onToggleMillis,
            onEditCustom = { showCustomTimingsSheet = true },
            locked = isArmedOrRunning,
            onBack = { showConfigPage = false }
        )
    } else {
        Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header with Back + History badge
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                }
                SectionHeader(
                    title = "Mi Apply",
                    subtitle = "HyperOS bootloader permission"
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(onClick = { showConfigPage = true }, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Rounded.Tune, contentDescription = "Burst & Timing Settings", modifier = Modifier.size(20.dp))
                }
                BadgedBox(
                    badge = {
                        if (state.historyRuns.isNotEmpty()) {
                            Badge { Text("${state.historyRuns.size}") }
                        }
                    }
                ) {
                    FilledTonalIconButton(onClick = { showHistorySheet = true }, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Rounded.History, contentDescription = "Run History", modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        // Pre-Flight Readiness Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ApplyReadinessPill(
                label = if (state.cookieToken.isNotBlank()) "✓ Token" else "1. Sign In",
                ready = state.cookieToken.isNotBlank(),
                onClick = onOpenWebLogin,
                modifier = Modifier.weight(1f)
            )
            val deviceClockOnly = state.ntpSync?.usedDeviceClockFallback == true
            ApplyReadinessPill(
                label = when {
                    state.ntpSync == null -> "2. Sync NTP"
                    deviceClockOnly -> "Device Clock"
                    else -> "✓ NTP Synced"
                },
                ready = state.ntpSync != null && !deviceClockOnly,
                warning = deviceClockOnly,
                onClick = onSyncNtp,
                modifier = Modifier.weight(1f)
            )
            ApplyReadinessPill(
                label = if (state.latency != null) "✓ ${state.latency.avgLatencyMs}ms" else "3. Latency",
                ready = state.latency != null,
                onClick = onMeasureLatency,
                modifier = Modifier.weight(1f)
            )
        }

        // NTP Failed Fallback Banner
        if (state.ntpFailedNeedsConfirm) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = StatusWarning.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, StatusWarning),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "NTP servers unreachable. Use device clock fallback?",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onConfirmDeviceClockFallback) {
                        Text("Use Clock")
                    }
                }
            }
        }

        // 1. Account & Token Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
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
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.AccountCircle, contentDescription = null, tint = MiOrange)
                        Text(
                            text = if (account.isSignedIn) account.displayName else "Xiaomi Community Session",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { showPasteDialog = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste Cookie", tint = MiCyan, modifier = Modifier.size(17.dp))
                        }
                        if (state.cookieToken.isNotBlank()) {
                            IconButton(onClick = onClearToken, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Clear Token", tint = StatusDanger, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }

                if (state.cookieToken.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onPress = {
                                        onRevealPress()
                                        tryAwaitRelease()
                                        onRevealRelease()
                                    }
                                )
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "Hold to Reveal Token",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = state.revealedToken ?: XiaomiCookieParser.maskTokenPreview(state.cookieToken),
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2
                                )
                            }
                            Icon(Icons.Rounded.Visibility, contentDescription = null, tint = MiCyan, modifier = Modifier.size(18.dp))
                        }
                    }
                } else {
                    Text(
                        if (account.isSignedIn) "Signed in, but the Mi Apply token isn't linked yet. Tap Link Token to fetch it automatically (no password needed), or Paste to import new_bbs_serviceToken."
                        else "Sign in once via Xiaomi WebView to link your account, or tap Paste to import new_bbs_serviceToken.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onOpenWebLogin,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            when {
                                state.cookieToken.isNotBlank() -> "Re-Sign In"
                                account.isSignedIn -> "Link Token"
                                else -> "Sign In"
                            },
                            maxLines = 1
                        )
                    }
                    OutlinedButton(
                        onClick = onCheckStatus,
                        enabled = state.cookieToken.isNotBlank() && state.accountState !is AccountApplyState.Checking,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Status", maxLines = 1)
                    }
                }

                AccountApplyStatusChip(state = state.accountState)
            }
        }

        // 2. Beijing Time & Network Telemetry Card (with merged Wi-Fi vs Mobile Latency comparison)
        // Always the next reset: the planned (or armed) one can be a day later.
        val effectiveMidnight = TriggerPlanner.nextMidnightBeijingMs(beijingNowMs)
        val remainingToMidnight = (effectiveMidnight - beijingNowMs).coerceAtLeast(0L)
        val clockParts = FormatUtils.formatBeijingClockParts(beijingNowMs, use12Hour, showMillis)
        val countdownStr = FormatUtils.formatCountdown(remainingToMidnight, showMillis)
        val localMidnightStr = FormatUtils.formatBeijingMidnightInLocal(effectiveMidnight, use12Hour)
        val ntpLabel = state.ntpSync?.let {
            if (it.usedDeviceClockFallback) return@let "Device Clock (not NTP synced)"
            val sign = if (it.offsetMs >= 0) "+" else ""
            "NTP ${sign}${it.offsetMs} ms (${it.serverUsed})"
        } ?: "NTP Unsynced (Device Clock)"

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, if (isArmedOrRunning) MiOrange.copy(alpha = 0.7f) else StatusWarning.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.Schedule, contentDescription = null, tint = StatusSuccess, modifier = Modifier.size(16.dp))
                        Text("Beijing (UTC+8)", style = MaterialTheme.typography.titleSmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        CompactTogglePill(
                            label = if (use12Hour) "12H" else "24H",
                            selected = use12Hour,
                            activeColor = MiCyan,
                            onClick = { onToggle12Hour(!use12Hour) }
                        )
                        CompactTogglePill(
                            label = ".ms",
                            selected = showMillis,
                            activeColor = StatusSuccess,
                            onClick = { onToggleMillis(!showMillis) }
                        )
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable(enabled = !state.isSyncingNtp, onClick = onSyncNtp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Sync,
                                    contentDescription = "Sync NTP",
                                    tint = StatusSuccess,
                                    modifier = Modifier
                                        .size(13.dp)
                                        .rotate(if (state.isSyncingNtp) spinAngle else 0f)
                                )
                                Spacer(Modifier.width(3.dp))
                                Text("NTP", style = MaterialTheme.typography.labelMedium, color = StatusSuccess)
                            }
                        }
                    }
                }

                // Digital ms clock + countdown
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = clockParts.mainDigits,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (clockParts.millisPart != null) {
                            Text(
                                text = ".${clockParts.millisPart}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                color = StatusWarning,
                                modifier = Modifier.padding(bottom = 2.dp)
                            )
                        }
                        if (clockParts.amPm != null) {
                            Text(
                                text = " ${clockParts.amPm}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = StatusWarning,
                                modifier = Modifier.padding(bottom = 3.dp)
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = if (use12Hour) "TO 12:00 AM" else "TO 00:00 CST",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = countdownStr,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.titleMedium,
                            color = MiOrange
                        )
                    }
                }

                TelemetryProgressBar(
                    dayProgress = FormatUtils.beijingProgressOfDay(beijingNowMs),
                    remainingToMidnightMs = remainingToMidnight,
                    isArmed = isArmedOrRunning
                )

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        Text(
                            text = "Local midnight $localMidnightStr  •  $ntpLabel",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                val lat = state.latency
                                if (lat != null) {
                                    LatencyBarsBadge(quality = lat.quality)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "HTTP ${lat.httpLatencyMs}ms • TCP ${lat.tcpLatencyMs}ms • Avg ${lat.avgLatencyMs}ms",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                } else {
                                    Icon(Icons.Rounded.Speed, contentDescription = null, tint = MiCyan, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("API latency unmeasured", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            TextButton(
                                onClick = onMeasureLatency,
                                enabled = !state.isMeasuringLatency,
                                modifier = Modifier.height(32.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text(if (state.isMeasuringLatency) "Probing..." else "Measure")
                            }
                        }

                        if (state.latencyByTransport.isNotEmpty()) {
                            val wifi = state.latencyByTransport["wifi"]
                            val mobile = state.latencyByTransport["mobile"]
                            val summary = buildString {
                                wifi?.let { append("Wi-Fi: ${it.avgLatencyMs}ms") }
                                if (wifi != null && mobile != null) append("  •  ")
                                mobile?.let { append("Mobile: ${it.avgLatencyMs}ms") }
                                if (wifi != null && mobile != null) {
                                    val faster = if (wifi.avgLatencyMs <= mobile.avgLatencyMs) "Wi-Fi" else "Mobile"
                                    append(" ($faster faster by ${abs(wifi.avgLatencyMs - mobile.avgLatencyMs)}ms)")
                                }
                            }
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.labelSmall,
                                color = StatusSuccess
                            )
                        }

                        val plan = state.triggerPlan
                        if (plan != null) {
                            Text(
                                text = "Targets · ${settings.timingProfile.displayName} · " +
                                    FormatUtils.formatBeijingDay(plan.primaryTriggerBeijingMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = MiOrange
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 2.dp, bottom = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                val colors = listOf(MiOrange, StatusSuccess, MiCyan, StatusWarning)
                                plan.triggerMomentsBeijingMs.forEachIndexed { idx, momentMs ->
                                    TriggerChip(
                                        label = FormatUtils.formatBeijingDisplay(momentMs, use12Hour, showMillis),
                                        accentColor = colors[idx % colors.size]
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Primary Burst / Apply Controls
        val accState = state.accountState
        val armDisabledReason: String? = when (accState) {
            is AccountApplyState.TokenExpired -> "Token expired (100004) — sign in again"
            is AccountApplyState.Approved -> "Account already approved"
            is AccountApplyState.Blocked -> "Account blocked until ${accState.until}"
            AccountApplyState.AccountTooNew -> "Account must be at least 30 days old"
            else -> if (state.cookieToken.isBlank()) "Sign in via WebView or Paste token first" else null
        }

        when (val runState = state.runState) {
            ApplyRunState.Preparing -> {
                Button(
                    onClick = {},
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text("Preparing: clock & latency...")
                }
                OutlinedButton(
                    onClick = onCancelRun,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Cancel", color = StatusDanger)
                }
            }
            is ApplyRunState.Armed -> {
                val fireLabel = FormatUtils.formatBeijingDay(runState.triggerAtBeijingMs) + " " +
                    FormatUtils.formatBeijingDisplay(runState.triggerAtBeijingMs, use12Hour, showMillis)
                Button(
                    onClick = {},
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                ) {
                    Icon(Icons.Rounded.Bolt, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (state.armedCountdown.isNotBlank()) "Armed (${state.armedCountdown}) • $fireLabel"
                        else "Armed • Fires at $fireLabel"
                    )
                }
                OutlinedButton(
                    onClick = onCancelRun,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = StatusDanger)
                    Spacer(Modifier.width(6.dp))
                    Text("Cancel Armed Schedule", color = StatusDanger)
                }
            }
            is ApplyRunState.Running -> {
                Button(
                    onClick = {},
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text("Firing Burst (${runState.sent} / ${runState.total})...")
                }
                OutlinedButton(
                    onClick = onCancelRun,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Cancel Burst", color = StatusDanger)
                }
            }
            else -> {
                Button(
                    onClick = {
                        keyboardController?.hide()
                        arm(false)
                    },
                    enabled = armDisabledReason == null && !state.isSubmitting,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MiOrange)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ScheduleSend, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Arm Midnight Burst (${settings.timingProfile.displayName})")
                }
                if (armDisabledReason != null) {
                    Text(
                        text = armDisabledReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = StatusWarning
                    )
                }
                OutlinedButton(
                    onClick = {
                        keyboardController?.hide()
                        onSubmitNow()
                    },
                    enabled = state.cookieToken.isNotBlank() && !state.isSubmitting,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isSubmitting) "Applying..." else "Apply Now", maxLines = 1)
                }
            }
        }

        // Latest result of Apply Now, Status or the armed burst
        if (state.lastResultTitle != CommunityApplyState().lastResultTitle) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(state.lastResultTitle, style = MaterialTheme.typography.titleSmall)
                    Text(
                        state.lastResultDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 5. Post-Approval Checklist (only when approved or unlock wait countdown active)
        if (state.accountState is AccountApplyState.Approved || settings.unlockWaitEndMs > 0L) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, StatusSuccess.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Verified, contentDescription = null, tint = StatusSuccess)
                        Text("Post-Approval Checklist", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        "1. Turn off Wi-Fi and use Mobile Data on your Xiaomi phone.\n" +
                            "2. Open Developer Options -> Mi Unlock Status -> Add account and device.\n" +
                            "3. Wait 72h / 168h if prompted by Fastboot.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (bindWaitEndMs == 0L) {
                        OutlinedButton(onClick = { bindWaitEndMs = System.currentTimeMillis() + 120_000L }, modifier = Modifier.fillMaxWidth()) {
                            Text("Start 2-min Pre-Bind Timer")
                        }
                    } else if (localNowMs < bindWaitEndMs) {
                        Text("Bind wait: ${FormatUtils.formatDuration(bindWaitEndMs - localNowMs)}", color = StatusWarning, style = MaterialTheme.typography.labelLarge)
                    } else {
                        Text("Ready to bind account in Mi Unlock Status!", color = StatusSuccess, style = MaterialTheme.typography.labelLarge)
                    }
                    Button(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.onFailure { onShowMessage("Developer Options unavailable on this device") }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Open Developer Options")
                    }
                    if (settings.unlockWaitEndMs > 0L) {
                        val left = settings.unlockWaitEndMs - localNowMs
                        Text(
                            text = if (left > 0L) "Unlock Wait Remaining: ${FormatUtils.formatDuration(left)}" else "Unlock Wait Complete!",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (left > 0L) StatusWarning else StatusSuccess
                        )
                        OutlinedButton(onClick = onClearUnlockWait, modifier = Modifier.fillMaxWidth()) {
                            Text("Clear Wait Timer")
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(onClick = { onStartUnlockWait(72) }, modifier = Modifier.weight(1f)) { Text("Track 72h") }
                            OutlinedButton(onClick = { onStartUnlockWait(168) }, modifier = Modifier.weight(1f)) { Text("Track 168h") }
                        }
                    }
                }
            }
        }

        // 6. Live Execution Log Card
        ExecutionLogCard(
            logs = state.logs,
            onCopy = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Mi Tool Plus Execution Log", onCopyLogs()))
                onShowMessage("Execution log copied (tokens redacted)")
            },
            onClear = onClearLogs,
            onExpand = { showFullscreenLog = true }
        )

        Spacer(Modifier.height(12.dp))
    }
    }

    if (showPasteDialog) {
        var input by remember { mutableStateOf("") }
        var invalid by remember { mutableStateOf(false) }
        MiAlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("Paste Xiaomi Token / Cookie") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it; invalid = false },
                        label = { Text("new_bbs_serviceToken or Cookie header") },
                        maxLines = 4,
                        isError = invalid,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (invalid) {
                        Text("Enter a valid token (>= 10 chars) or Cookie string containing new_bbs_serviceToken=...", color = StatusDanger, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val extracted = XiaomiCookieParser.extractTokenFromInput(input)
                    if (extracted.length < 10) {
                        invalid = true
                    } else {
                        showPasteDialog = false
                        onCookieChange(extracted)
                    }
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showCustomTimingsSheet) {
        CustomTimingsBottomSheet(
            entries = settings.customTimingsMs,
            use12HourClock = use12Hour,
            showMilliseconds = showMillis,
            onSave = {
                onCustomTimingsSave(it)
                showCustomTimingsSheet = false
            },
            onDismiss = { showCustomTimingsSheet = false }
        )
    }

    if (showHistorySheet) {
        ApplyHistoryBottomSheet(
            runs = state.historyRuns,
            onDeleteRun = onDeleteHistoryRun,
            onCopyLogs = { logs: List<ApplyLogEntry> ->
                val txt = logs.joinToString("\n") { "[${it.beijingFormatted}] [${it.level.name}] ${it.message}" }
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Mi Tool Plus Run Log", txt))
                onShowMessage("Run log copied")
            },
            onDismiss = { showHistorySheet = false }
        )
    }

    if (showFullscreenLog) {
        FullscreenLogDialog(
            logs = state.logs,
            onCopy = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Mi Tool Plus Execution Log", onCopyLogs()))
                onShowMessage("Execution log copied (tokens redacted)")
            },
            onClear = onClearLogs,
            onDismiss = { showFullscreenLog = false }
        )
    }

    val finished = state.runState as? ApplyRunState.Finished
    if (finished != null) {
        ApplyResultBottomSheet(
            finished = finished,
            onDismiss = onDismissResult,
            onOpenDeveloperOptions = {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { onShowMessage("Developer Options unavailable on this device") }
            },
            onArmTomorrow = { arm(true) }
        )
    }
}

@Composable
private fun ApplyReadinessPill(
    label: String,
    ready: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    warning: Boolean = false
) {
    val fg: Color = when {
        ready -> StatusSuccess
        warning -> StatusWarning
        else -> MiOrange
    }
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = fg.copy(alpha = 0.13f),
        border = BorderStroke(1.dp, fg.copy(alpha = 0.35f))
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ApplyConfigPage(
    settings: com.maheshtechnicals.mitoolplus.data.model.MiApplySettings,
    onProfileSelect: (TimingProfile) -> Unit,
    onNtpServerSelect: (NtpServerOption) -> Unit,
    onBurstCountChange: (Int) -> Unit,
    onBurstIntervalChange: (Int) -> Unit,
    onToggleKeepScreenOn: (Boolean) -> Unit,
    onToggle12Hour: (Boolean) -> Unit,
    onToggleMillis: (Boolean) -> Unit,
    onEditCustom: () -> Unit,
    locked: Boolean,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            SectionHeader(
                title = "Burst & Timing",
                subtitle = "${settings.timingProfile.displayName} • ${settings.burstCount} shots @ ${settings.burstIntervalMs} ms • ${settings.ntpServer.host}"
            )
        }
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
            if (locked) {
                Text(
                    "A burst is armed. Cancel it to change these settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusWarning
                )
            }
            Text("Timing Profile", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TimingProfile.entries.forEach { profile ->
                    FilterChip(
                        selected = settings.timingProfile == profile,
                        onClick = { onProfileSelect(profile) },
                        enabled = !locked,
                        label = { Text(profile.displayName) }
                    )
                }
            }
            if (settings.timingProfile == TimingProfile.CUSTOM) {
                OutlinedButton(
                    onClick = { onEditCustom() },
                    enabled = !locked,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Edit Custom Offsets (${settings.customTimingsMs.size} targets)")
                }
            }

            Text("NTP Server", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NtpServerOption.entries.forEach { opt ->
                    FilterChip(
                        selected = settings.ntpServer == opt,
                        onClick = { onNtpServerSelect(opt) },
                        enabled = !locked,
                        label = { Text(opt.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    )
                }
            }

            val countSliderState = remember {
                SliderState(
                    value = settings.burstCount.toFloat(),
                    steps = 0,
                    trackRange = BurstEngine.MIN_BURST_COUNT.toFloat()..BurstEngine.MAX_BURST_COUNT.toFloat()
                )
            }
            LaunchedEffect(settings.burstCount) {
                if (countSliderState.value.roundToInt() != settings.burstCount) {
                    countSliderState.value = settings.burstCount.toFloat()
                }
            }
            Column {
                Text("Burst Shot Count: ${settings.burstCount}", style = MaterialTheme.typography.labelLarge)
                Slider(
                    state = countSliderState,
                    enabled = !locked,
                    onValueChange = { v ->
                        countSliderState.value = v
                        onBurstCountChange(v.roundToInt())
                    }
                )
            }

            val intervalSliderState = remember {
                SliderState(
                    value = settings.burstIntervalMs.toFloat(),
                    steps = 0,
                    trackRange = BurstEngine.MIN_BURST_INTERVAL_MS.toFloat()..BurstEngine.MAX_BURST_INTERVAL_MS.toFloat()
                )
            }
            LaunchedEffect(settings.burstIntervalMs) {
                if (intervalSliderState.value.roundToInt() != settings.burstIntervalMs) {
                    intervalSliderState.value = settings.burstIntervalMs.toFloat()
                }
            }
            Column {
                Text("Burst Interval: ${settings.burstIntervalMs} ms", style = MaterialTheme.typography.labelLarge)
                Slider(
                    state = intervalSliderState,
                    enabled = !locked,
                    onValueChange = { v ->
                        intervalSliderState.value = v
                        onBurstIntervalChange(v.roundToInt())
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Keep Screen On While Armed", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Optional: the armed burst also runs with the screen off",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = settings.keepScreenOn, onCheckedChange = onToggleKeepScreenOn)
            }

            }
        }
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Clock Display", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.use12HourClock,
                        onClick = { onToggle12Hour(!settings.use12HourClock) },
                        label = { Text(if (settings.use12HourClock) "12-hour" else "24-hour") }
                    )
                    FilterChip(
                        selected = settings.showMilliseconds,
                        onClick = { onToggleMillis(!settings.showMilliseconds) },
                        label = { Text("Show milliseconds") }
                    )
                }
            }
        }
    }
}
