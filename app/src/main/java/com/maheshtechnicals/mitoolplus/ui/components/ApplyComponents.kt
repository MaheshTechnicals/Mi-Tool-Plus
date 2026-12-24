package com.maheshtechnicals.mitoolplus.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.FormattedClockParts
import com.maheshtechnicals.mitoolplus.core.timing.TriggerPlanner
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyHistoryRun
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogEntry
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
import com.maheshtechnicals.mitoolplus.data.model.ApplyOutcome
import com.maheshtechnicals.mitoolplus.data.model.ApplyRunState
import com.maheshtechnicals.mitoolplus.data.model.LatencyQuality
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusDanger
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import com.maheshtechnicals.mitoolplus.ui.theme.StatusWarning
import java.util.Locale

@Composable
fun ExecutionLogCard(
    logs: List<ApplyLogEntry>,
    onCopy: () -> Unit,
    onClear: (() -> Unit)?,
    onExpand: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    maxHeightDp: Int = 230
) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.Terminal, contentDescription = null, tint = MiCyan, modifier = Modifier.size(18.dp))
                    Text("Execution Log (${logs.size})", style = MaterialTheme.typography.titleMedium)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onCopy, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy Log", tint = MiCyan, modifier = Modifier.size(17.dp))
                    }
                    if (onClear != null) {
                        IconButton(onClick = onClear, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Clear Log", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                        }
                    }
                    if (onExpand != null) {
                        IconButton(onClick = onExpand, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.OpenInFull, contentDescription = "Expand Log", tint = StatusSuccess, modifier = Modifier.size(17.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            val containerMod = if (maxHeightDp > 0) {
                Modifier.fillMaxWidth().height(maxHeightDp.dp)
            } else {
                Modifier.fillMaxWidth()
            }

            Box(
                modifier = containerMod
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(10.dp)
            ) {
                if (logs.isEmpty()) {
                    Text(
                        text = "Execution events (NTP sync, latency probes, status checks, burst shots) will appear here.",
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(logs, key = { it.id }) { entry ->
                            val msgColor = when (entry.level) {
                                ApplyLogLevel.INFO -> MiCyan
                                ApplyLogLevel.SUCCESS -> StatusSuccess
                                ApplyLogLevel.WARNING -> StatusWarning
                                ApplyLogLevel.ERROR -> StatusDanger
                            }
                            Text(
                                text = "[${entry.beijingFormatted}] ${entry.message}",
                                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp),
                                color = msgColor,
                                overflow = TextOverflow.Clip
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun FullscreenLogDialog(
    logs: List<ApplyLogEntry>,
    onCopy: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Full Execution Log", style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }
                ExecutionLogCard(
                    logs = logs,
                    onCopy = onCopy,
                    onClear = onClear,
                    onExpand = null,
                    maxHeightDp = 0,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
fun AccountApplyStatusChip(state: AccountApplyState, modifier: Modifier = Modifier) {
    val (label, color) = when (state) {
        AccountApplyState.NotChecked -> "Not Checked" to MaterialTheme.colorScheme.onSurfaceVariant
        AccountApplyState.Checking -> "Checking..." to MiCyan
        AccountApplyState.ReadyToApply -> "Ready to Apply" to StatusSuccess
        is AccountApplyState.Approved -> "Approved (${state.until})" to StatusSuccess
        is AccountApplyState.Blocked -> "Blocked (${state.until})" to StatusDanger
        AccountApplyState.AccountTooNew -> "Account < 30 Days" to StatusWarning
        AccountApplyState.TokenExpired -> "Token Expired (100004)" to StatusDanger
        is AccountApplyState.Unknown -> state.note.take(28) to StatusWarning
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.5f))
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@Composable
fun LatencyBarsBadge(quality: LatencyQuality, modifier: Modifier = Modifier) {
    val (label, color, activeBars) = when (quality) {
        LatencyQuality.GREAT -> Triple("GREAT", StatusSuccess, 3)
        LatencyQuality.GOOD -> Triple("GOOD", MiCyan, 2)
        LatencyQuality.POOR -> Triple("POOR", StatusWarning, 1)
    }
    val animatedColor by animateColorAsState(targetValue = color, label = "latencyColor")

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = animatedColor.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, animatedColor.copy(alpha = 0.5f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(1.5.dp), verticalAlignment = Alignment.Bottom) {
                for (bar in 1..3) {
                    Box(
                        modifier = Modifier
                            .width(2.5.dp)
                            .height((bar * 3 + 2).dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (bar <= activeBars) animatedColor else animatedColor.copy(alpha = 0.25f))
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            Text(text = label, color = animatedColor, style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp))
        }
    }
}

@Composable
fun TriggerChip(label: String, accentColor: Color, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = accentColor.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f))
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            color = accentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            maxLines = 1
        )
    }
}

@Composable
fun CompactTogglePill(
    label: String,
    selected: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (selected) activeColor.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (selected) activeColor.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 10.5.sp,
            color = if (selected) activeColor else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            maxLines = 1
        )
    }
}

@Composable
fun TelemetryProgressBar(
    dayProgress: Float,
    remainingToMidnightMs: Long,
    isArmed: Boolean
) {
    val inFinalMinute = remainingToMidnightMs in 0..60_000L
    val sweepProgress by animateFloatAsState(
        targetValue = if (inFinalMinute) {
            1f - (remainingToMidnightMs / 60_000f).coerceIn(0f, 1f)
        } else {
            dayProgress.coerceIn(0f, 1f)
        },
        animationSpec = tween(120),
        label = "telemetrySweep"
    )
    val accentStart = if (inFinalMinute || isArmed) MiOrange else StatusSuccess
    val accentEnd = if (inFinalMinute || isArmed) StatusWarning else MiCyan
    val trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
    ) {
        val barHeight = size.height
        val radius = CornerRadius(barHeight / 2f, barHeight / 2f)
        drawRoundRect(color = trackColor, cornerRadius = radius)
        val fillWidth = (size.width * sweepProgress).coerceAtLeast(barHeight)
        drawRoundRect(
            brush = Brush.horizontalGradient(listOf(accentStart, accentEnd)),
            size = Size(fillWidth, barHeight),
            cornerRadius = radius
        )
        if (inFinalMinute) {
            for (i in 1..11) {
                val x = size.width * (i / 12f)
                drawLine(
                    color = StatusWarning.copy(alpha = 0.6f),
                    start = Offset(x, 0f),
                    end = Offset(x, barHeight),
                    strokeWidth = 1.2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApplyResultBottomSheet(
    finished: ApplyRunState.Finished,
    onDismiss: () -> Unit,
    onOpenDeveloperOptions: () -> Unit,
    onArmTomorrow: () -> Unit
) {
    val (title, subtitle, accentColor) = when (finished.outcome) {
        ApplyOutcome.APPROVED -> Triple(
            "Bootloader Unlock Approved!",
            "Valid until ${finished.validUntil.ifBlank { "1 year" }}. Bind your device in Developer Options.",
            StatusSuccess
        )
        ApplyOutcome.QUOTA_REACHED -> Triple(
            "Daily Quota Reached",
            "Retry at next 00:00 Beijing Time (${finished.retryAfter.ifBlank { "00:00 UTC+8" }}).",
            StatusWarning
        )
        ApplyOutcome.BLOCKED -> Triple(
            "Account Blocked / Cooldown",
            "Blocked until ${finished.retryAfter.ifBlank { "later" }}.",
            StatusDanger
        )
        ApplyOutcome.TOKEN_EXPIRED -> Triple(
            "Session Token Expired",
            "Sign in via Xiaomi WebView again to refresh your token.",
            StatusDanger
        )
        ApplyOutcome.NO_RESPONSE -> Triple(
            "No Definitive Response",
            "Check Execution Log for individual shot details.",
            MiCyan
        )
        ApplyOutcome.CANCELLED -> Triple(
            "Schedule Cancelled",
            "No quota consumed.",
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        ApplyOutcome.MISSED -> Triple(
            "Missed Midnight",
            "The 00:00 Beijing reset had already passed, so nothing was sent.",
            StatusWarning
        )
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (finished.outcome == ApplyOutcome.APPROVED) Icons.Rounded.Verified else Icons.Rounded.Analytics,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(32.dp)
                )
            }

            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = accentColor, textAlign = TextAlign.Center)

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(finished.requestsSent.toString(), style = MaterialTheme.typography.titleMedium)
                        Text("Requests", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(String.format(Locale.US, "%.1f ms", finished.avgDriftMs), style = MaterialTheme.typography.titleMedium)
                        Text("Avg Drift", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(finished.badResponseCount.toString(), style = MaterialTheme.typography.titleMedium)
                        Text("Errors", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (finished.outcome == ApplyOutcome.APPROVED) {
                Button(
                    onClick = onOpenDeveloperOptions,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Verified, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open Developer Options")
                }
            } else if (finished.outcome == ApplyOutcome.QUOTA_REACHED || finished.outcome == ApplyOutcome.MISSED) {
                Button(
                    onClick = {
                        onDismiss()
                        onArmTomorrow()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Arm for Tomorrow 00:00 CST")
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Done")
            }
            Spacer(Modifier.height(14.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApplyHistoryBottomSheet(
    runs: List<ApplyHistoryRun>,
    onDeleteRun: (Long) -> Unit,
    onCopyLogs: (List<ApplyLogEntry>) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedRun by remember { mutableStateOf<ApplyHistoryRun?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (selectedRun == null) "Run History (${runs.size})" else "Run Log Details",
                    style = MaterialTheme.typography.titleLarge
                )
                if (selectedRun != null) {
                    TextButton(onClick = { selectedRun = null }) { Text("Back to Runs") }
                }
            }

            val active = selectedRun
            if (active != null) {
                Text(
                    text = "${active.profile} • ${active.outcome.name} • Burst ${active.burstCount}x${active.burstIntervalMs}ms • NTP ${active.ntpOffsetMs}ms",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ExecutionLogCard(
                    logs = active.logs,
                    onCopy = { onCopyLogs(active.logs) },
                    onClear = null,
                    maxHeightDp = 320
                )
            } else if (runs.isEmpty()) {
                Text(
                    text = "No burst runs recorded yet. Arm a midnight burst or submit an application to see telemetry history here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(runs, key = { it.id }) { run ->
                        val badgeColor = when (run.outcome) {
                            ApplyOutcome.APPROVED -> StatusSuccess
                            ApplyOutcome.QUOTA_REACHED, ApplyOutcome.MISSED -> StatusWarning
                            ApplyOutcome.BLOCKED, ApplyOutcome.TOKEN_EXPIRED -> StatusDanger
                            else -> MiCyan
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { selectedRun = run },
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(FormatUtils.formatRunDate(run.startedAtMs), style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        text = "${run.profile} • ${run.requestsSent} reqs • Avg drift ${String.format(Locale.US, "%.1f", run.avgDriftMs)} ms",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = badgeColor.copy(alpha = 0.16f)
                                ) {
                                    Text(
                                        text = run.outcome.name,
                                        color = badgeColor,
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                                IconButton(onClick = { onDeleteRun(run.id) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete run")
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomTimingsBottomSheet(
    entries: List<Int>,
    use12HourClock: Boolean,
    showMilliseconds: Boolean,
    onSave: (List<Int>) -> Unit,
    onDismiss: () -> Unit
) {
    var list by remember(entries) { mutableStateOf(entries) }
    var inputText by remember { mutableStateOf("59400") }
    var inputError by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        // Scrolls: with many offsets (or in landscape) the Save button would otherwise be off screen.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Custom Trigger Offsets (ms after 23:59:00)", style = MaterialTheme.typography.titleLarge)
            Text(
                "Valid range: 58000 (23:59:58.000) to 59999 (23:59:59.999), max 12 targets.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = {
                        inputText = it.filter { ch -> ch.isDigit() }.take(5)
                        inputError = null
                    },
                    label = { Text("Offset (ms)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = inputError != null,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                )
                Button(
                    onClick = {
                        val ms = inputText.toIntOrNull()
                        if (ms == null || !TriggerPlanner.isValidCustomTiming(ms)) {
                            inputError = "Enter 58000–59999"
                        } else if (list.size >= TriggerPlanner.MAX_CUSTOM_TIMINGS) {
                            inputError = "Max 12 targets"
                        } else {
                            list = TriggerPlanner.validateCustomTimings(list + ms)
                        }
                    },
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Add")
                }
            }
            if (inputError != null) {
                Text(inputError!!, color = StatusDanger, style = MaterialTheme.typography.bodySmall)
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                list.forEach { offsetMs ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${FormatUtils.formatOffsetMsFrom2359(offsetMs, use12HourClock, showMilliseconds)} ($offsetMs ms)",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            IconButton(
                                onClick = { if (list.size > 1) list = list.filterNot { it == offsetMs } },
                                enabled = list.size > 1
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Remove")
                            }
                        }
                    }
                }
            }

            Button(
                onClick = { onSave(list) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Save Custom Offsets")
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
