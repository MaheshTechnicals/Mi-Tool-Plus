package com.maheshtechnicals.mitoolplus.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maheshtechnicals.mitoolplus.BuildConfig
import com.maheshtechnicals.mitoolplus.R
import com.maheshtechnicals.mitoolplus.ui.theme.DarkBackground
import com.maheshtechnicals.mitoolplus.ui.theme.MiCyan
import com.maheshtechnicals.mitoolplus.ui.theme.MiOrange
import com.maheshtechnicals.mitoolplus.ui.theme.StatusSuccess
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen 3D Android flashing animated splash screen featuring perspective USB-OTG packet
 * streaming, 3D partition stack assembly, dual-axis orbital gyroscope rings, and the Mi Tool Plus emblem.
 */
@Composable
fun AndroidFlashingSplashScreen(
    onFinished: () -> Unit
) {
    val density = LocalDensity.current.density
    val progress = remember { Animatable(0f) }
    val pulseTransition = rememberInfiniteTransition(label = "splashPulse")
    val ambientSpin by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbitalSpin"
    )
    val packetPhase by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "packetPhase"
    )

    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 2150, easing = FastOutSlowInEasing)
        )
        delay(220)
        onFinished()
    }

    val p = progress.value
    val flashPercent = ((p / 0.88f).coerceIn(0f, 1f) * 100f).toInt()

    // Camera 3D tilt choreography: sweeps through dynamic isometric angle and settles crisp forward
    val phoneRotY = (-22f * (1f - p)) + (sin(p * PI.toFloat() * 2f) * 6f * (1f - p))
    val phoneRotX = (14f * (1f - p)) + 3f
    val logoPopScale = if (p < 0.75f) 0.86f + 0.14f * (p / 0.75f) else 1f + 0.04f * sin(((p - 0.75f) / 0.25f) * PI.toFloat())
    val successFlashAlpha = ((p - 0.82f) / 0.18f).coerceIn(0f, 1f)

    val telemetryStage = when {
        p < 0.22f -> "fastboot getvar product :: USB-OTG READY"
        p < 0.45f -> "sending 'boot' (64 MB) -> sparse stream..."
        p < 0.68f -> "writing 'super' [A/B] -> FastbootD"
        p < 0.88f -> "patching vbmeta + verifying partitions..."
        else -> "OKAY [ ALL PARTITIONS FLASHED ]"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF06080D),
                        DarkBackground,
                        Color(0xFF0D1420),
                        Color(0xFF07090E)
                    )
                )
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onFinished
            ),
        contentAlignment = Alignment.Center
    ) {
        // Background 3D grid horizon & volumetric energy rings
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val cy = h * 0.43f

            // Subtle radial glow behind 3D stage
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        MiCyan.copy(alpha = 0.20f + 0.12f * successFlashAlpha),
                        MiOrange.copy(alpha = 0.10f),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = w * 0.62f
                ),
                radius = w * 0.62f,
                center = Offset(cx, cy)
            )

            // Perspective ground grid lines receding in depth below the phone
            val gridTop = h * 0.62f
            val gridBottom = h * 0.94f
            for (row in 0..5) {
                val t = row / 5f
                val y = gridTop + (gridBottom - gridTop) * (t * t)
                drawLine(
                    color = MiCyan.copy(alpha = 0.06f + 0.08f * (1f - t)),
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = 1.2f
                )
            }
            for (col in -4..4) {
                val topX = cx + col * (w * 0.08f)
                val botX = cx + col * (w * 0.26f)
                drawLine(
                    color = MiCyan.copy(alpha = 0.08f),
                    start = Offset(topX, gridTop),
                    end = Offset(botX, gridBottom),
                    strokeWidth = 1.2f
                )
            }

            // Completion emerald shockwave ring
            if (successFlashAlpha > 0f) {
                val waveRadius = w * (0.18f + 0.44f * successFlashAlpha)
                drawCircle(
                    color = StatusSuccess.copy(alpha = (1f - successFlashAlpha) * 0.55f),
                    radius = waveRadius,
                    center = Offset(cx, cy),
                    style = Stroke(width = 4f)
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top subtle pill badge
            Surface(
                shape = RoundedCornerShape(50),
                color = Color(0xFF151C2A).copy(alpha = 0.85f),
                border = BorderStroke(1.dp, MiCyan.copy(alpha = 0.35f)),
                modifier = Modifier.alpha((0.7f + p * 0.3f).coerceIn(0f, 1f))
            ) {
                Text(
                    text = "ANDROID FASTBOOT • OTG ENGINE",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.4.sp,
                    color = MiCyan,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }

            // Centerpiece 3D Perspective Stage
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(370.dp),
                contentAlignment = Alignment.Center
            ) {
                // 3D tilted smartphone chassis + extruded depth + animated partition layers + USB stream
                Box(
                    modifier = Modifier
                        .size(230.dp, 330.dp)
                        .graphicsLayer {
                            rotationY = phoneRotY
                            rotationX = phoneRotX
                            scaleX = logoPopScale
                            scaleY = logoPopScale
                            cameraDistance = 18f * density
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cw = size.width
                        val ch = size.height
                        val bodyW = cw * 0.72f
                        val bodyH = ch * 0.76f
                        val left = (cw - bodyW) / 2f
                        val top = ch * 0.04f

                        // 3D Extruded Chassis Depth Shadow & Titanium Sidewall
                        for (layer in 8 downTo 1) {
                            val dx = -layer * 1.8f * (phoneRotY / 20f).coerceIn(-1.2f, 1.2f)
                            val dy = layer * 1.4f
                            drawRoundRect(
                                color = Color(0xFF1C2538).copy(alpha = 0.45f),
                                topLeft = Offset(left + dx, top + dy),
                                size = Size(bodyW, bodyH),
                                cornerRadius = CornerRadius(34f, 34f)
                            )
                        }

                        // Phone Main Glass Body
                        drawRoundRect(
                            brush = Brush.linearGradient(
                                colors = listOf(Color(0xFF182235), Color(0xFF0C101A)),
                                start = Offset(left, top),
                                end = Offset(left + bodyW, top + bodyH)
                            ),
                            topLeft = Offset(left, top),
                            size = Size(bodyW, bodyH),
                            cornerRadius = CornerRadius(34f, 34f)
                        )
                        drawRoundRect(
                            brush = Brush.linearGradient(
                                colors = listOf(MiCyan.copy(alpha = 0.75f), MiOrange.copy(alpha = 0.75f))
                            ),
                            topLeft = Offset(left, top),
                            size = Size(bodyW, bodyH),
                            cornerRadius = CornerRadius(34f, 34f),
                            style = Stroke(width = 3.2f)
                        )

                        // Inner OLED Viewport
                        val scrPad = 14f
                        val scrLeft = left + scrPad
                        val scrTop = top + scrPad
                        val scrW = bodyW - scrPad * 2f
                        val scrH = bodyH - scrPad * 2f
                        drawRoundRect(
                            color = Color(0xFF060910),
                            topLeft = Offset(scrLeft, scrTop),
                            size = Size(scrW, scrH),
                            cornerRadius = CornerRadius(24f, 24f)
                        )

                        // Scanline sweep across OLED screen
                        val scanY = scrTop + (scrH * ((p * 2.2f) % 1f))
                        drawLine(
                            brush = Brush.horizontalGradient(
                                colors = listOf(Color.Transparent, MiCyan.copy(alpha = 0.65f), Color.Transparent)
                            ),
                            start = Offset(scrLeft + 6f, scanY),
                            end = Offset(scrLeft + scrW - 6f, scanY),
                            strokeWidth = 3f
                        )

                        // 3D Exploded Partition Plates assembling inside phone chipset viewport
                        val partitionSpecs = listOf(
                            Triple(0.18f, MiOrange, 0.14f),
                            Triple(0.32f, MiCyan, 0.34f),
                            Triple(0.46f, Color(0xFFA855F7), 0.56f),
                            Triple(0.60f, StatusSuccess, 0.76f)
                        )
                        partitionSpecs.forEachIndexed { idx, (targetFracY, color, threshold) ->
                            val localAnim = ((p - threshold * 0.45f) / 0.35f).coerceIn(0f, 1f)
                            val plateH = 18f
                            val plateW = scrW * 0.74f
                            val floatOffset = (1f - localAnim) * (24f + idx * 10f)
                            val px = scrLeft + (scrW - plateW) / 2f + (1f - localAnim) * ((idx % 2 * 2 - 1) * 14f)
                            val py = scrTop + scrH * (0.44f + targetFracY * 0.48f) - floatOffset

                            // 3D bevel under partition slice
                            drawRoundRect(
                                color = color.copy(alpha = 0.16f + 0.18f * localAnim),
                                topLeft = Offset(px, py + 4f),
                                size = Size(plateW, plateH),
                                cornerRadius = CornerRadius(8f, 8f)
                            )
                            drawRoundRect(
                                color = color.copy(alpha = 0.28f + 0.45f * localAnim),
                                topLeft = Offset(px, py),
                                size = Size(plateW, plateH),
                                cornerRadius = CornerRadius(8f, 8f),
                                style = Stroke(width = 1.8f)
                            )
                        }

                        // USB-C Bottom Port & Rising Data Packet Energy Helix
                        val portX = cw * 0.5f
                        val portTopY = top + bodyH
                        val cableBottomY = ch * 0.99f

                        drawRoundRect(
                            color = MiOrange.copy(alpha = 0.9f),
                            topLeft = Offset(portX - 18f, portTopY - 4f),
                            size = Size(36f, 12f),
                            cornerRadius = CornerRadius(5f, 5f)
                        )

                        // Helix stream beams + luminous packets entering USB-C port
                        val streamPath = Path().apply {
                            moveTo(portX, cableBottomY)
                            lineTo(portX, portTopY)
                        }
                        drawPath(
                            path = streamPath,
                            brush = Brush.verticalGradient(
                                colors = listOf(Color.Transparent, MiCyan.copy(alpha = 0.85f), MiOrange)
                            ),
                            style = Stroke(width = 4.5f, cap = StrokeCap.Round)
                        )

                        for (k in 0..4) {
                            val frac = (packetPhase + k * 0.2f) % 1f
                            val py = cableBottomY - frac * (cableBottomY - portTopY + 55f)
                            val pxOffset = sin((frac * 4f + k) * PI.toFloat()) * 11f
                            val pktColor = if (k % 2 == 0) MiCyan else MiOrange
                            drawCircle(
                                color = pktColor.copy(alpha = (1f - frac * 0.35f)),
                                radius = 5.5f,
                                center = Offset(portX + pxOffset, py)
                            )
                        }
                    }

                    // Dual 3D Tilted Gyroscope Rings orbiting the centerpiece logo inside upper viewport
                    Box(
                        modifier = Modifier
                            .offset(y = (-72).dp)
                            .size(134.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        // Outer Orange Gyro Ring
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    rotationX = 58f
                                    rotationZ = ambientSpin
                                    cameraDistance = 14f * density
                                }
                        ) {
                            drawCircle(
                                brush = Brush.sweepGradient(
                                    listOf(MiOrange, Color.Transparent, MiOrange.copy(alpha = 0.85f), Color.Transparent, MiOrange)
                                ),
                                radius = size.minDimension / 2f - 4f,
                                style = Stroke(width = 4.2f)
                            )
                        }

                        // Inner Cyan Counter-Spinning Gyro Ring
                        Canvas(
                            modifier = Modifier
                                .size(110.dp)
                                .graphicsLayer {
                                    rotationY = 54f
                                    rotationZ = -ambientSpin * 1.4f
                                    cameraDistance = 14f * density
                                }
                        ) {
                            drawCircle(
                                brush = Brush.sweepGradient(
                                    listOf(MiCyan, Color.Transparent, MiCyan.copy(alpha = 0.85f), Color.Transparent, MiCyan)
                                ),
                                radius = size.minDimension / 2f - 4f,
                                style = Stroke(width = 3.8f)
                            )
                        }

                        // Core App Logo Crest floating in 3D space
                        Surface(
                            modifier = Modifier
                                .size(76.dp)
                                .graphicsLayer {
                                    rotationY = sin(ambientSpin * PI.toFloat() / 180f) * 8f
                                    cameraDistance = 14f * density
                                },
                            shape = RoundedCornerShape(22.dp),
                            color = Color(0xFF101624),
                            border = BorderStroke(
                                1.5.dp,
                                Brush.linearGradient(listOf(MiOrange, MiCyan))
                            ),
                            shadowElevation = 14.dp
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.app_logo_mark),
                                contentDescription = "Mi Tool Plus Logo",
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(10.dp)
                                    .clip(RoundedCornerShape(14.dp))
                            )
                        }
                    }
                }
            }

            // Bottom Brand Identity & Live Flashing Progress Telemetry
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Mi Tool Plus",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    letterSpacing = 0.5.sp
                )
                Text(
                    text = "Xiaomi Unlock • Mi Flash • Universal FastbootD • Mi Apply",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF9AA5BC)
                )

                Spacer(Modifier.height(4.dp))

                // Fastboot Progress Bar & Telemetry Strip
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.86f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF121826).copy(alpha = 0.9f))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = telemetryStage,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = if (p >= 0.88f) StatusSuccess else MiCyan,
                            maxLines = 1
                        )
                        Text(
                            text = "$flashPercent%",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (p >= 0.88f) StatusSuccess else MiOrange
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF1E283B))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fraction = (p / 0.88f).coerceIn(0.02f, 1f))
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(
                                    Brush.horizontalGradient(
                                        colors = if (p >= 0.88f) {
                                            listOf(MiCyan, StatusSuccess)
                                        } else {
                                            listOf(MiOrange, MiCyan)
                                        }
                                    )
                                )
                        )
                    }
                }

                Text(
                    text = "v${BuildConfig.VERSION_NAME} • Tap anywhere to skip",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF64748B)
                )
            }
        }
    }
}
