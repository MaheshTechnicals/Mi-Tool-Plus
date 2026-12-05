package com.miforge.mitool.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.miforge.mitool.core.FormatUtils
import com.miforge.mitool.data.model.CommunityApplyState
import com.miforge.mitool.ui.components.SectionHeader
import com.miforge.mitool.ui.theme.MiOrange
import com.miforge.mitool.ui.theme.StatusWarning
import kotlinx.coroutines.delay

@Composable
fun CommunityApplyScreen(
    state: CommunityApplyState,
    onCookieChange: (String) -> Unit,
    onAutoSubmitChange: (Boolean) -> Unit,
    onOffsetChange: (Int) -> Unit,
    onSubmit: () -> Unit,
    onBack: () -> Unit
) {
    var beijingClock by remember { mutableStateOf(FormatUtils.currentBeijingTime()) }
    var countdown by remember { mutableStateOf(FormatUtils.countdownToBeijingMidnight()) }

    LaunchedEffect(Unit) {
        while (true) {
            beijingClock = FormatUtils.currentBeijingTime()
            countdown = FormatUtils.countdownToBeijingMidnight()
            delay(1000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            SectionHeader(
                title = "Mi Apply",
                subtitle = "HyperOS Community Bootloader Permission"
            )
        }

        // Live Beijing Time Quota Clock Card
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        "Beijing Time (UTC+8)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(beijingClock, style = MaterialTheme.typography.displaySmall, color = StatusWarning)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        "Next Quota Reset",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(countdown, style = MaterialTheme.typography.titleLarge, color = MiOrange)
                }
            }
        }

        // Token & Timing Config Card
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                OutlinedTextField(
                    value = state.cookieToken,
                    onValueChange = onCookieChange,
                    label = { Text("Mi Community Token / new_bbs_serviceToken") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-Submit at 00:00 CST", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Automatically sends unlock request right as daily quota opens",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = state.autoSubmitAtMidnightCst, onCheckedChange = onAutoSubmitChange)
                }

                Column {
                    Text(
                        "Network Latency Offset: ${state.offsetMillis} ms",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Slider(
                        value = state.offsetMillis.toFloat(),
                        onValueChange = { onOffsetChange(it.toInt()) },
                        valueRange = -1000f..500f
                    )
                }

                Button(
                    onClick = onSubmit,
                    enabled = !state.isSubmitting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isSubmitting) "Submitting..." else "Submit / Arm Unlock Request")
                }
            }
        }

        // Result Card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(state.lastResultTitle, style = MaterialTheme.typography.titleMedium)
                Text(
                    state.lastResultDetail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
