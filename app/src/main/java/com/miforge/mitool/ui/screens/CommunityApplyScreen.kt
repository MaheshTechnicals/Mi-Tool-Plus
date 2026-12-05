package com.miforge.mitool.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.miforge.mitool.core.FormatUtils
import com.miforge.mitool.data.model.CommunityApplyState
import com.miforge.mitool.data.model.MiAccountSession
import com.miforge.mitool.ui.components.SectionHeader
import com.miforge.mitool.ui.theme.MiOrange
import com.miforge.mitool.ui.theme.StatusSuccess
import com.miforge.mitool.ui.theme.StatusWarning
import kotlinx.coroutines.delay

@Composable
fun CommunityApplyScreen(
    state: CommunityApplyState,
    account: MiAccountSession,
    onOpenWebLogin: () -> Unit,
    onCookieChange: (String) -> Unit,
    onAutoSubmitChange: (Boolean) -> Unit,
    onOffsetChange: (Int) -> Unit,
    onSubmitNow: () -> Unit,
    onToggleArm: () -> Unit,
    onBack: () -> Unit
) {
    var beijingClock by remember { mutableStateOf(FormatUtils.currentBeijingTime()) }
    var countdown by remember { mutableStateOf(FormatUtils.countdownToBeijingMidnight()) }
    var showToken by remember { mutableStateOf(false) }
    val keyboardController = LocalSoftwareKeyboardController.current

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
                OutlinedButton(
                    onClick = onOpenWebLogin,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (account.hasCommunityToken) "Re-Sign In via Xiaomi WebView (Refresh Token)"
                        else "Sign in via Xiaomi WebView (Auto-Token)"
                    )
                }

                OutlinedTextField(
                    value = state.cookieToken,
                    onValueChange = onCookieChange,
                    label = { Text("Mi Community Token / new_bbs_serviceToken") },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showToken) "Hide token" else "Show token"
                            )
                        }
                    },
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
                            "Arms a countdown timer to fire right as daily quota opens",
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
                    onClick = {
                        keyboardController?.hide()
                        onSubmitNow()
                    },
                    enabled = !state.isSubmitting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    if (state.isSubmitting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isSubmitting) "Checking & Applying..." else "Check Status & Submit Now")
                }

                if (state.autoSubmitAtMidnightCst) {
                    OutlinedButton(
                        onClick = {
                            keyboardController?.hide()
                            onToggleArm()
                        },
                        enabled = !state.isSubmitting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(
                            imageVector = if (state.isArmed) Icons.Rounded.TimerOff else Icons.AutoMirrored.Rounded.ScheduleSend,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (state.isArmed) "Disarm Timer (${state.armedCountdown})"
                            else "Arm Auto-Submit for 00:00 CST"
                        )
                    }
                }
            }
        }

        // Result Card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = if (state.isApproved) StatusSuccess.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = state.lastResultTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (state.isApproved) StatusSuccess else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    state.lastResultDetail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
